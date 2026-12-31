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
 * 并镜像 JS 的多源排序（失败源沉底）与 ls 轮询（`ls=1` 优先，命中公告再试 `0/2`）。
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
     * do.php 的 ls 轮询顺序：优先 1；`mm.kk456.top` 这类代理按 (musicno+ls+device)
     * 哈希路由上游节点，命中公告/错号时换 0/2 可能路由到有真源的节点。
     */
    private val LS_VALUES = listOf("1", "0", "2")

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
        if (hosts.isEmpty()) {
            MiliLog.warn("NATIVE-SONG 源池为空（用户已清空歌曲源）")
            lastDetailOverride = "empty-source-pool"
            return null
        }
        MiliLog.info("NATIVE-SONG 开始 编号=$musicno 源数=${hosts.size}")
        var lastDetail = "no-source"

        for ((index, host) in hosts.withIndex()) {
            val tokenRes = runCatching { fetchToken(channel, host, mac) }.getOrElse {
                MiliLog.warn("NATIVE-SONG i.php 异常 源=$host ${it.javaClass.simpleName}: ${it.message}")
                TokenResult(0, null, -1, it.message.orEmpty())
            }
            if (tokenRes.token.isNullOrEmpty()) {
                lastDetail = "i.php ${describeToken(tokenRes)}"
                demote(host)
                continue
            }
            var hostDetail = "no-url"
            var accepted: String? = null
            for (ls in LS_VALUES) {
                val resp = runCatching { fetchSongUrl(channel, host, mac, musicno, tokenRes.token, ls, resolution, h265) }
                    .getOrElse {
                        MiliLog.warn("NATIVE-SONG do.php 异常 源=$host ${it.javaClass.simpleName}: ${it.message}")
                        DoResult(0, -1, "", it.message.orEmpty())
                    }
                if (resp.code == 200 && resp.url.isNotEmpty()) {
                    if (isTrustedSongUrl(resp.url, musicno)) {
                        accepted = resp.url
                        break
                    }
                    // 「版本停用公告」/demo/错号地址：不是所点歌曲。换 ls 再试（代理按 ls 路由上游节点），
                    // 绝不能把它当成功源置顶（否则公告视频会被下载播放并缓存）。
                    val urlHost = runCatching { java.net.URI(resp.url).host }.getOrNull() ?: "?"
                    hostDetail = "拒绝(${rejectReason(resp.url, musicno)}) urlHost=$urlHost"
                    MiliLog.warn(
                        "NATIVE-SONG 拒绝非歌曲地址 编号=$musicno 源=$host ls=$ls urlHost=$urlHost " +
                            "原因=${rejectReason(resp.url, musicno)}",
                    )
                    continue
                }
                // do.php 层失败（403 风控 / 500 上游失败）：换 ls 无意义，直接换源。
                if (resp.httpStatus == 403 || resp.code == 403) Eac19WindowGuard.noteRiskBlocked()
                hostDetail = "do.php ${describeDo(resp)}"
                break
            }
            if (accepted != null) {
                promote(host)
                lastHost = host
                val elapsed = System.currentTimeMillis() - startedAt
                val urlHost = runCatching { java.net.URI(accepted).host }.getOrNull() ?: "?"
                MiliLog.info(
                    "NATIVE-SONG 取址成功 编号=$musicno 源=$host urlHost=$urlHost " +
                        "第${index + 1}个源 用时=${elapsed}ms",
                )
                return accepted
            }
            lastDetail = hostDetail
            demote(host)
        }

        val elapsed = System.currentTimeMillis() - startedAt
        lastDetailOverride = lastDetail
        MiliLog.error("NATIVE-SONG 全部源失败 编号=$musicno 详情=$lastDetail 用时=${elapsed}ms")
        return null
    }

    /** 最近一次失败原因（供下载失败提示使用）。 */
    @Volatile
    var lastDetailOverride: String = ""
        private set

    /**
     * 取址自检：对当前源池里的每个源依次跑一遍 i.php → do.php，
     * 返回逐源结果（耗时/失败原因，含 HTTP 状态与风控提示）。
     */
    fun probe(musicno: String, resolution: String = "720"): String {
        val hosts = snapshotHosts()
        if (hosts.isEmpty()) return "源池为空：请在「歌曲源」里添加源或恢复默认"
        val sb = StringBuilder()
        for (host in hosts) {
            sb.append(host).append(" -> ").append(probeHost(host, musicno, resolution)).append('\n')
        }
        return sb.toString().trimEnd()
    }

    /** 单源检测：跑一遍 i.php → do.php，返回一行结果（含真歌/公告/失败原因）。 */
    fun probeHost(host: String, musicno: String, resolution: String = "720"): String {
        val channel = fetch ?: return "原生取址通道未安装"
        val mac = runCatching { DeviceMac.effective() }.getOrDefault(sn)
        val started = System.currentTimeMillis()
        return runCatching {
            val tokenRes = fetchToken(channel, host, mac)
            if (tokenRes.token.isNullOrEmpty()) {
                "i.php 失败(${describeToken(tokenRes)}) (${System.currentTimeMillis() - started}ms)"
            } else {
                val t1 = System.currentTimeMillis()
                var lastReject = ""
                var lastFail = ""
                var okHost = ""
                var okLs = ""
                var usedLs = ""
                for (ls in LS_VALUES) {
                    usedLs = if (usedLs.isEmpty()) ls else "$usedLs/$ls"
                    val resp = fetchSongUrl(channel, host, mac, musicno, tokenRes.token, ls, resolution, false)
                    if (resp.code == 200 && resp.url.isNotEmpty()) {
                        if (isTrustedSongUrl(resp.url, musicno)) {
                            okHost = runCatching { java.net.URI(resp.url).host }.getOrNull().orEmpty()
                            okLs = ls
                            break
                        }
                        val urlHost = runCatching { java.net.URI(resp.url).host }.getOrNull() ?: "?"
                        lastReject = "拒绝(${rejectReason(resp.url, musicno)}) urlHost=$urlHost"
                        continue
                    }
                    lastFail = "do.php 失败(${describeDo(resp)})"
                    break
                }
                val elapsed = System.currentTimeMillis() - t1
                when {
                    okLs.isNotEmpty() -> "真歌 urlHost=$okHost (ls=$okLs, ${elapsed}ms)"
                    lastFail.isNotEmpty() -> "i.php OK / $lastFail (${elapsed}ms)"
                    else -> "i.php OK / $lastReject（ls=$usedLs 均非真歌）(${elapsed}ms)"
                }
            }
        }.getOrElse { "异常 ${it.javaClass.simpleName}: ${it.message}" }
    }

    /**
     * 取址结果校验：真歌 URL 的文件名恒为 `<musicno>.ts`（兼容 .ls/.mp4），
     * 且不得落在「版本停用公告」域名（wb66.cn / ai679.cn / ac16.vip）下。
     * 公告/demo 地址对任何歌号都返回同一个文件（如 10188555.ts），两条任一不合即拒绝。
     * 注意：源站自身域名（如 gz.ac16.vip）不在此列，只有公告**文件**所在域名才拒。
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

    private data class TokenResult(val httpStatus: Int, val token: String?, val code: Int, val msg: String)

    private data class DoResult(val httpStatus: Int, val code: Int, val url: String, val msg: String)

    /** 把 HTTP 失败/业务失败描述成人能看懂的一行。 */
    private fun describeToken(r: TokenResult): String = when {
        r.httpStatus != 0 && r.httpStatus != 200 -> "HTTP ${r.httpStatus}"
        r.code != 200 -> "code=${r.code} ${r.msg}".trim()
        else -> "无 token"
    }

    private fun describeDo(r: DoResult): String = when {
        r.httpStatus == 403 -> "HTTP 403 出口IP风控/试用窗口到期(换公网IP/重启光猫可恢复)"
        r.httpStatus != 0 && r.httpStatus != 200 -> "HTTP ${r.httpStatus}"
        r.code == 403 -> "code=403 出口IP风控"
        r.code == 200 -> "空地址"
        else -> "code=${r.code} ${r.msg}".trim()
    }

    private fun fetchToken(channel: (String) -> String?, host: String, mac: String): TokenResult {
        val ts = System.currentTimeMillis() / 1000
        val params = "appid=$APP_ID&mac=${mac}_$sn&sn=$sn&time=$ts&ver=$VER&vn=$VN"
        val sign = md5(params + APP_KEY)
        val (status, json) = httpJson(channel, "$host/i.php?$params&sign=$sign")
        if (json == null) return TokenResult(status, null, -1, "non-json")
        val code = json.optInt("code")
        if (code != 200) {
            val msg = json.optString("msg")
            MiliLog.warn("NATIVE-SONG token 失败 源=$host http=$status code=$code msg=$msg")
            return TokenResult(status, null, code, msg)
        }
        return TokenResult(status, json.optString("token").takeIf { it.isNotEmpty() }, code, "")
    }

    private fun fetchSongUrl(
        channel: (String) -> String?,
        host: String,
        mac: String,
        musicno: String,
        token: String,
        ls: String,
        resolution: String,
        h265: Boolean,
    ): DoResult {
        val ts = System.currentTimeMillis() / 1000
        // 参数顺序、原始 token 中的 "=" 以及签名拼接必须与原 APK 一致（同 ktv_api.js）。
        val params = "appid=$APP_ID&device=${mac}_$sn&ish265=${if (h265) "1" else "0"}&ls=$ls" +
            "&musicno=$musicno&resolution=$resolution&sn=$sn&time=$ts&token=$token"
        val sign = md5(params + SDK_KEY)
        val (status, json) = httpJson(channel, "$host/music/do.php?$params&sign=$sign")
        if (json == null) {
            if (status != 200) MiliLog.warn("NATIVE-SONG do.php HTTP $status 源=$host ls=$ls")
            return DoResult(status, -1, "", "non-json")
        }
        val code = json.optInt("code")
        val msg = json.optString("msg")
        if (code != 200) MiliLog.warn("NATIVE-SONG do.php 源=$host ls=$ls code=$code msg=$msg")
        return DoResult(status, code, json.optString("data"), msg)
    }

    /** 裸 GET 并解析信封 `{status, body, error}`：返回 (HTTP 状态, body 的 JSON)。 */
    private fun httpJson(channel: (String) -> String?, url: String): Pair<Int, JSONObject?> {
        val raw = channel(url) ?: return Pair(0, null)
        val envelope = runCatching { JSONObject(raw) }.getOrNull() ?: return Pair(0, null)
        val status = envelope.optInt("status")
        if (status !in 200..299) {
            return Pair(status, null)
        }
        val body = envelope.optString("body")
        if (body.isBlank()) return Pair(status, null)
        return Pair(status, runCatching { JSONObject(body) }.getOrNull())
    }

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
