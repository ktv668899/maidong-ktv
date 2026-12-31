package com.local.ktv

import android.content.Context
import android.content.SharedPreferences

/**
 * 歌曲源（取址接口 host）配置。
 *
 * 歌曲源站会轮换/失效/对旧版本发「版本停用公告」，所以源池必须可维护：
 *   - 内置默认池 [DEFAULT_HOSTS]（随版本发布，与 `ktv_api.js` 的 `CONFIG.HOSTS` 保持一致）；
 *   - 用户在「设置 → 歌曲源」里手动增删/排序后的列表保存在 SharedPreferences，优先于默认池；
 *   - 取址失败时运行期仍会「成功源置顶、失败源沉底」（见 [SongUrlResolver] 与 JS 侧 sourceOrder）。
 *
 * 维护建议：源池变更优先通过 `ktv_api.js` 热更新（JS 主路径），
 * 原生兜底 [SongUrlResolver] 的默认池同步改这里并发版。
 */
object SongSourceConfig {
    private const val PREFS = "ktv_sources"
    private const val KEY_HOSTS = "hosts"
    private const val KEY_PREFETCH = "prefetch_enabled"

    /**
     * 默认源池。
     *
     * 2026-12-31 实测：`e.ac19.cn` 返回真歌（`txog.ktvsky.com/.../<musicno>.ts`）；
     * `mm.kk456.top` 把任何歌都换成「版本停用公告」文件（wb66.cn，18,248,220 字节）；
     * `zk.ktv1.top:6677` do.php 超时/500；`w.w345.my` 只剩 HTML 跳转；`desktok.top` 404；
     * `w345.my` 时好时坏。失效源留在池里只做后备（有 URL 校验挡着，不会被当成功源）。
     */
    val DEFAULT_HOSTS: List<String> = listOf(
        "http://e.ac19.cn",
        "http://gz.ac16.vip",
        "http://w345.my",
        "http://desktok.top",
        "http://zk.ktv1.top:6677",
        "http://w.w345.my",
        "http://mm.kk456.top",
    )

    /** 「版本停用公告」类地址的域名（出现这些域名一律拒绝）。 */
    val ANNOUNCE_URL_HOSTS: List<String> = listOf("wb66.cn", "ai679.cn", "ac16.vip")

    @Volatile private var cached: List<String>? = null
    @Volatile private var prefs: SharedPreferences? = null

    /** 配置版本号：每次保存/重置 +1，供 [SongUrlResolver] 感知配置变化后重置源顺序。 */
    @Volatile var version: Int = 0
        private set

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            cached = null
            version++
        }
    }

    /**
     * 当前生效的源池（用户配置优先，未配置用默认池）。
     * 注意：用户把源全部删掉时返回**空列表**（尊重用户选择，不偷偷恢复默认）。
     */
    fun hosts(): List<String> = cached ?: load().also { cached = it }

    private fun load(): List<String> {
        val p = prefs ?: return DEFAULT_HOSTS
        // 没保存过 → 默认池；保存过（哪怕保存的是空串）→ 严格按保存内容来。
        if (!p.contains(KEY_HOSTS)) return DEFAULT_HOSTS
        val saved = p.getString(KEY_HOSTS, "").orEmpty()
        if (saved.isBlank()) return emptyList()
        return saved.split('\n').mapNotNull { normalize(it) }.distinct()
    }

    fun save(hosts: List<String>) {
        val clean = hosts.mapNotNull { normalize(it) }.distinct()
        // 用 contains(KEY_HOSTS) 区分「没配置」和「配置为空」：空列表也要落盘，避免删光后自动恢复默认。
        prefs?.edit()?.putString(KEY_HOSTS, clean.joinToString("\n"))?.apply()
        cached = clean
        version++
    }

    fun reset() {
        prefs?.edit()?.remove(KEY_HOSTS)?.apply()
        cached = DEFAULT_HOSTS
        version++
    }

    /** 窗口有效时是否预下载「已点」队列接下来的 2 首（默认关，避免白耗出口 IP 额度）。 */
    fun prefetchEnabled(): Boolean = prefs?.getBoolean(KEY_PREFETCH, false) == true

    fun setPrefetchEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_PREFETCH, enabled)?.apply()
    }

    /** 是否处于「用户自定义」状态（用于界面提示）。 */
    fun isCustomized(): Boolean = prefs?.contains(KEY_HOSTS) == true

    /**
     * 把用户输入规整成合法 host：`e.ac19.cn` / `http://e.ac19.cn/` → `http://e.ac19.cn`；
     * 非法（空、无主机名、非 http/https）返回 null。
     */
    fun normalize(input: String?): String? {
        val text = input?.trim().orEmpty()
        if (text.isEmpty() || text.contains(' ')) return null
        val withScheme = if (text.startsWith("http://", true) || text.startsWith("https://", true)) {
            text
        } else {
            "http://$text"
        }
        val uri = runCatching { java.net.URI(withScheme) }.getOrNull() ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        if (uri.scheme?.lowercase() != "http" && uri.scheme?.lowercase() != "https") return null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "${uri.scheme?.lowercase()}://$host$port"
    }

    /** 判断 URL 是否来自公告/广告类域名。 */
    fun isAnnounceHost(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: return false
        return ANNOUNCE_URL_HOSTS.any { bad -> host == bad || host.endsWith(".$bad") }
    }
}
