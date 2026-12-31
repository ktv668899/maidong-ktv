package com.local.ktv

import android.util.Log
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Collections

/**
 * 歌曲取址的**原生兜底实现**。
 *
 * ## 为什么需要它
 * 取址原本完全依赖隐藏 WebView 里的 `ktv_api.js`。但在一部分老电视盒子/投影上
 * （实测：极米 H1S / GMUI2.0 / Android 5.1.1 / API 22）**WebView 不可用**：
 * `KtvJsBridge` 永远 `isReady()==false`，`SongApiClient` 等 15 秒后只能回退到数据库里的
 * `cloud_url`，取不到就报「无法生成下载地址」。特征是**远程日志里连一条 `JS ...` 都没有**
 * （JS 从没跑起来）。
 *
 * ## 做法
 * 用 Kotlin 复刻 `ktv_api.js` 的同一套协议：
 * `GET <host>/i.php`（取 token）→ `GET <host>/music/do.php`（取播放地址），
 * 并镜像 JS 的多源排序（失败源沉底）。
 *
 * ⚠️ 它**必须走与 JS 相同的 HTTP 通道**（[KtvJsBridge.rawCleanGet] 的裸 Socket，
 * 只发 Host + Accept），否则会被源站风控拒绝（带 UA/Connection 头会被判"异常行为"）。
 *
 * ⚠️ 这里的 APP_ID/APP_KEY/SDK_KEY/HOSTS 是 `ktv_api.js` CONFIG 的镜像。
 * 源站配置若变更，JS 可热更新而这里需要发版 —— 因此它**只作为兜底**：
 * WebView 可用时仍以 JS 为准（见 [SongApiClient.getSongDownloadUrl]）。
 */
object SongUrlResolver {
    private const val TAG = "SongUrlResolver"

    // ── 以下与 assets/mobile/ktv_api.js 的 CONFIG 保持一致 ──
    // 注意 VER/VN 与 KtvJsBridge 注入 JS 时覆盖的值一致（不是 JS 文件里的原始值）。
    private const val APP_ID = "d4eeacc6cec3434fbc8c41608a3056a0"
    private const val APP_KEY = "024210cba40d4385a93e6c2d3249bfb5"
    private const val SDK_KEY = "19042303a8374f67ae3fe1e25c97936f"
    private const val VER = "2.0"
    private const val VN = "4.1.3.03281430"
    private const val TIMEOUT_MS = 8_000

    /**
     * 运行时源优先级（与 JS 一样：解析失败的源沉到队尾）。
     * 初始顺序来自 [SongSourceConfig.hosts]（用户在「设置 → 歌曲源」里可改，未改则用内置默认池）；
     * 配置变化（[SongSourceConfig.version] 递增）时自动重置。
     */
    private val hostOrder: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile private var hostOrderVersion: Int = -1

    /** 配置变化后重置源顺序（设置页保存/重置/添加源后调用；内部也会按 version 自动检测）。 */
    fun refreshHosts() {
        synchronized(hostOrder) {
            hostOrder.clear()
            hostOrder.addAll(SongSourceConfig.hosts())
            hostOrderVersion = SongSourceConfig.version
        }
    }

    private fun snapshotHosts(): List<String> {
        if (hostOrderVersion != SongSourceConfig.version) refreshHosts()
        synchronized(hostOrder) {
            if (hostOrder.isEmpty()) hostOrder.addAll(SongSourceConfig.hosts())
            return hostOrder.toList()
        }
    }

    @Volatile private var fetch: ((String) -> String?)? = null

    @Volatile private var sn: String = KtvJsBridge.DEVICE_SN

    /**
     * 最近一次取址命中的源 host。
     * 供 `SongApiClient.lastSongSourceHost()` 使用 —— 走原生兜底时 JS 的
     * `reportSongResult` 不会触发，否则日志里「请求源=」永远是空的。
     */
    @Volatile
    var lastHost: String = ""
        private set

    /**
     * 安装取址通道。
     * @param fetch 干净的 HTTP GET（应传 [KtvJsBridge.rawCleanGet]）；
     *              入参 url，返回 `{"status":..,"body":..,"error":..}` 的 JSON 字符串。
     */
    fun install(fetch: (String) -> String?) {
        this.fetch = fetch
        refreshHosts()
        Log.i(TAG, "native song url resolver installed (${snapshotHosts().size} hosts)")
    }

    /** 下载阶段发现该源返回的是公告/失效文件时把它沉底（下次取址自动换源）。 */
    fun demoteHost(host: String) {
        if (host.isNotBlank()) demote(host)
    }

    private fun demote(host: String) {
        synchronized(hostOrder) {
            val index = hostOrder.indexOf(host)
            if (index >= 0 && index < hostOrder.size - 1) {
                hostOrder.removeAt(index)
                hostOrder.add(host)
            }
        }
    }

    private fun promote(host: String) {
        synchronized(hostOrder) {
            val index = hostOrder.indexOf(host)
            if (index > 0) {
                hostOrder.removeAt(index)
                hostOrder.add(0, host)
            }
        }
    }

    /** 依次尝试各源，返回可用的播放地址；全部失败返回 null。 */
    fun resolve(musicno: String, resolution: String = "720", h265: Boolean = false): String? {
        if (musicno.isBlank()) return null
        val channel = fetch ?: run {
            MiliLog.warn("NATIVE-SONG 未安装取址通道，跳过原生兜底")
            return null
        }
        val mac = runCatching { DeviceMac.effective() }.getOrDefault(sn)
        val startedAt = System.currentTimeMillis()
        val hosts = snapshotHosts()
        MiliLog.info("NATIVE-SONG 开始 编号=$musicno 源数=${hosts.size}")
        var lastDetail = "no-source"

        for ((index, host) in hosts.withIndex()) {
            val token = runCatching { fetchToken(channel, host, mac) }.getOrElse {
                MiliLog.warn("NATIVE-SONG i.php 异常 源=$host ${it.javaClass.simpleName}: ${it.message}")
                null
            }
            if (token.isNullOrEmpty()) {
                lastDetail = "token-fail"
                demote(host)
                continue
            }
            val url = runCatching { fetchSongUrl(channel, host, mac, musicno, token, resolution, h265) }
                .getOrElse {
                    MiliLog.warn("NATIVE-SONG do.php 异常 源=$host ${it.javaClass.simpleName}: ${it.message}")
                    null
                }
            if (!url.isNullOrEmpty()) {
                if (isTrustedSongUrl(url, musicno)) {
                    promote(host)
                    lastHost = host
                    val elapsed = System.currentTimeMillis() - startedAt
                    val urlHost = runCatching { java.net.URI(url).host }.getOrNull() ?: "?"
                    MiliLog.info(
                        "NATIVE-SONG 取址成功 编号=$musicno 源=$host urlHost=$urlHost " +
                            "第${index + 1}个源 用时=${elapsed}ms",
                    )
                    return url
                }
                // 「版本停用公告」/demo/错号地址：不是所点歌曲。按失败处理、沉底、换下一源，
                // 绝不能把它当成功源置顶（否则公告视频会被下载播放并缓存）。
                val urlHost = runCatching { java.net.URI(url).host }.getOrNull() ?: "?"
                MiliLog.warn(
                    "NATIVE-SONG 拒绝非歌曲地址 编号=$musicno 源=$host urlHost=$urlHost " +
                        "原因=${rejectReason(url, musicno)}",
                )
                lastDetail = "announcement-or-mismatch"
                demote(host)
                continue
            }
            lastDetail = "no-url"
            demote(host)
        }

        val elapsed = System.currentTimeMillis() - startedAt
        MiliLog.error("NATIVE-SONG 全部源失败 编号=$musicno 详情=$lastDetail 用时=${elapsed}ms")
        return null
    }

    /**
     * 取址自检：对 [DEFAULT_HOSTS] 里的每个源依次跑一遍 i.php → do.php，
     * 返回逐源结果（耗时/失败原因）。下载失败弹窗里的「重新自检」按钮调用，
     * 用于判断是源站不可用还是本机网络被风控。
     */
    fun probe(musicno: String, resolution: String = "720"): String {
        val sb = StringBuilder()
        for (host in snapshotHosts()) {
            sb.append(host).append(" -> ").append(probeHost(host, musicno, resolution)).append('\n')
        }
        return sb.toString().trimEnd()
    }

    /** 单源检测：跑一遍 i.php → do.php，返回一行结果（含真歌/公告/失败判定）。 */
    fun probeHost(host: String, musicno: String, resolution: String = "720"): String {
        val channel = fetch ?: return "原生取址通道未安装"
        val mac = runCatching { DeviceMac.effective() }.getOrDefault(sn)
        val started = System.currentTimeMillis()
        return runCatching {
            val token = fetchToken(channel, host, mac)
            if (token.isNullOrEmpty()) {
                "i.php 失败 (${System.currentTimeMillis() - started}ms)"
            } else {
                val t1 = System.currentTimeMillis()
                val url = fetchSongUrl(channel, host, mac, musicno, token, resolution, false)
                val elapsed = System.currentTimeMillis() - t1
                when {
                    url.isNullOrEmpty() -> "i.php OK / do.php 失败 (${elapsed}ms)"
                    isTrustedSongUrl(url, musicno) ->
                        "真歌 urlHost=${runCatching { java.net.URI(url).host }.getOrNull()} (${elapsed}ms)"
                    else -> "拒绝(${rejectReason(url, musicno)}) urlHost=${runCatching { java.net.URI(url).host }.getOrNull()} (${elapsed}ms)"
                }
            }
        }.getOrElse { "异常 ${it.javaClass.simpleName}: ${it.message}" }
    }

    /**
     * 取址结果校验：真歌 URL 的文件名恒为 `<musicno>.ts`（兼容 .ls/.mp4），
     * 且不得落在「版本停用公告」域名（wb66.cn / ai679.cn / ac16.vip）下。
     * 公告/demo 地址对任何歌号都返回同一个文件（如 10188555.ts），两条任一不合即拒绝。
     */
    fun isTrustedSongUrl(url: String, musicno: String): Boolean {
        if (url.isBlank() || musicno.isBlank()) return false
        if (SongSourceConfig.isAnnounceHost(url)) return false
        val name = urlFileName(url) ?: return false
        return name == "$musicno.ts" || name == "$musicno.ls" || name == "$musicno.mp4"
    }

    private fun rejectReason(url: String, musicno: String): String = when {
        SongSourceConfig.isAnnounceHost(url) -> "announcement-host"
        else -> "filename-mismatch(${urlFileName(url) ?: "?"}!= $musicno.ts)"
    }

    private fun urlFileName(url: String): String? = runCatching {
        val path = java.net.URI(url).path ?: return null
        path.substringAfterLast('/').takeIf { it.isNotEmpty() }
    }.getOrNull()

    // ─── 协议实现 ───────────────────────────────────────

    private fun fetchToken(channel: (String) -> String?, host: String, mac: String): String? {
        val ts = System.currentTimeMillis() / 1000
        val params = "appid=$APP_ID&mac=${mac}_$sn&sn=$sn&time=$ts&ver=$VER&vn=$VN"
        val sign = md5(params + APP_KEY)
        val json = getJson(channel, "$host/i.php?$params&sign=$sign") ?: return null
        if (json.optInt("code") != 200) {
            MiliLog.warn("NATIVE-SONG token 失败 源=$host code=${json.optInt("code")} msg=${json.optString("msg")}")
            return null
        }
        return json.optString("token").takeIf { it.isNotEmpty() }
    }

    private fun fetchSongUrl(
        channel: (String) -> String?,
        host: String,
        mac: String,
        musicno: String,
        token: String,
        resolution: String,
        h265: Boolean,
    ): String? {
        val ts = System.currentTimeMillis() / 1000
        // 参数顺序、原始 token 中的 "=" 以及签名拼接必须与原 APK 一致（同 ktv_api.js）。
        val params = "appid=$APP_ID&device=${mac}_$sn&ish265=${if (h265) "1" else "0"}&ls=1" +
            "&musicno=$musicno&resolution=$resolution&sn=$sn&time=$ts&token=$token"
        val sign = md5(params + SDK_KEY)
        val json = getJson(channel, "$host/music/do.php?$params&sign=$sign") ?: return null
        val code = json.optInt("code")
        if (code != 200) {
            MiliLog.warn("NATIVE-SONG do.php 源=$host code=$code msg=${json.optString("msg")}")
            return null
        }
        return json.optString("data").takeIf { it.isNotEmpty() }
    }

    /** 解析 request() 的信封 `{status, body, error}`，再把 body 解析为 JSON。 */
    private fun getJson(channel: (String) -> String?, url: String): JSONObject? {
        val raw = channel(url) ?: return null
        val envelope = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val status = envelope.optInt("status")
        if (status !in 200..299) {
            MiliLog.warn(
                "NATIVE-SONG HTTP $status ${runCatching { java.net.URI(url).host }.getOrNull()} " +
                    "err=${envelope.optString("error").take(80)}",
            )
            return null
        }
        val body = envelope.optString("body")
        if (body.isBlank()) return null
        return runCatching { JSONObject(body) }.getOrElse {
            MiliLog.warn("NATIVE-SONG 响应非 JSON: ${body.take(120)}")
            null
        }
    }

    // 广告过滤已按需求全部移除: 原生取址结果(原 isTrustedSongUrl/wb66/IP/R2/文件名校验)不再拦截。

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
