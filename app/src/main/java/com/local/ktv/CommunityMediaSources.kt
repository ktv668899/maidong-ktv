package com.local.ktv

import android.content.Context
import android.database.Cursor
import android.provider.MediaStore
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections

/**
 * 公开开源社区维护的歌词 / 音频兜底源。
 *
 * 设计原则：
 *  - 只接**合法公开**的接口与用户自有音频，不接商业平台的非官方音频接口；
 *  - 歌词：LRCLIB（开源社区维护的同步 LRC 数据库，免 Key、免登录，已实测中文歌曲可用）；
 *  - 音频主路径：本机媒体库（用户自己放进平板的 mp3/m4a/flac 等，按歌名/歌手匹配）
 *    + 用户在「设置 → 歌曲源 → 在线音频源」填的自己有权限使用的音频接口
 *    （约定 `GET <endpoint>?title=&artist=` → `{"audioUrl":"...","lrc":"..."}`，
 *    也兼容自建 Navidrome/Subsonic 前置代理）；
 *  - Openverse / Internet Archive 是 CC/公共领域开放音频索引，与中文 KTV 曲库几乎不重合，
 *    且本地实测常超时，因此默认关闭，仅在用户手动打开时才查；
 *  - 全部网络请求带 5s 超时、LRCLIB 结果落盘缓存，失败静默返回 null。
 */
object CommunityMediaSources {
    data class AudioHit(val url: String, val source: String, val lrc: String?, val license: String?)

    private const val PREFS = "ktv_community_media"
    private const val KEY_AUDIO_ENDPOINT = "audio_endpoint"
    private const val KEY_AUDIO_FIRST = "audio_first"
    private const val KEY_PUBLIC_AUDIO = "public_audio_search"
    private const val TIMEOUT_MS = 5_000
    private const val MAX_BYTES = 1_200_000
    private const val LOCAL_MATCH_SCORE = 0.55

    @Volatile private var ctx: Context? = null
    private val memoryLyrics = Collections.synchronizedMap(HashMap<String, String>())
    @Volatile private var localScanAt = 0L
    @Volatile private var localHits: List<LocalTrack> = emptyList()

    private data class LocalTrack(val id: Long, val title: String, val artist: String, val name: String)

    fun init(context: Context) {
        ctx = context.applicationContext
    }

    /** 点歌优先走「音频 + LRCLIB 同步歌词」，命中即跳过视频下载（默认开）。 */
    fun audioFirstEnabled(): Boolean = ctx
        ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ?.getBoolean(KEY_AUDIO_FIRST, true) != false

    fun setAudioFirstEnabled(enabled: Boolean) {
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putBoolean(KEY_AUDIO_FIRST, enabled)?.apply()
    }

    /** 是否额外查询 Openverse / Internet Archive（默认关：实测不稳定且几乎无中文 KTV 曲目）。 */
    fun publicAudioSearchEnabled(): Boolean = ctx
        ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ?.getBoolean(KEY_PUBLIC_AUDIO, false) == true

    fun setPublicAudioSearchEnabled(enabled: Boolean) {
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putBoolean(KEY_PUBLIC_AUDIO, enabled)?.apply()
    }

    /** 用户自配置的在线音频源（null 表示只用内置公开源）。 */
    fun customAudioEndpoint(): String? = ctx
        ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ?.getString(KEY_AUDIO_ENDPOINT, null)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    fun setCustomAudioEndpoint(endpoint: String?) {
        val clean = endpoint?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putString(KEY_AUDIO_ENDPOINT, clean)?.apply()
    }

    /** 拉取同步 LRC（LRCLIB），带内存 + 磁盘缓存。 */
    fun fetchLyrics(title: String?, artist: String?): String? {
        val t = title?.trim().orEmpty()
        if (t.isEmpty()) return null
        val a = artist?.trim().orEmpty()
        val key = md5("${t.lowercase()}|${a.lowercase()}")
        memoryLyrics[key]?.let { return it }
        val cacheFile = cacheFile(key)
        if (cacheFile.isFile) {
            val text = runCatching { cacheFile.readText(Charsets.UTF_8) }.getOrNull()
            if (!text.isNullOrBlank()) {
                memoryLyrics[key] = text
                return text
            }
        }
        val q = if (a.isEmpty()) t else "$t $a"
        val lrc = runCatching {
            val params = "track_name=${enc(t)}" + (if (a.isEmpty()) "" else "&artist_name=${enc(a)}")
            extractLrc(runCatching { JSONObject(httpGet("https://lrclib.net/api/get?$params")) }.getOrNull())
        }.getOrNull() ?: runCatching {
            // 精确匹配不到时用搜索接口（同名翻唱/不同歌手写法）
            val arr = httpGet("https://lrclib.net/api/search?q=${enc(q)}")
            val items = org.json.JSONArray(arr)
            for (i in 0 until minOf(items.length(), 5)) {
                val item = items.optJSONObject(i) ?: continue
                extractLrc(item)?.let { return@runCatching it }
            }
            null
        }.getOrNull()
        if (!lrc.isNullOrBlank()) {
            memoryLyrics[key] = lrc
            runCatching {
                cacheFile.parentFile?.mkdirs()
                cacheFile.writeText(lrc, Charsets.UTF_8)
            }
        }
        return lrc
    }

    /** 本机音乐库里可用的音频数量（用于设置界面显示）。 */
    fun localAudioCount(): Int = runCatching { scanLocalAudio(force = false).size }.getOrDefault(0)

    /**
     * 按歌名+歌手查找可播放音频，优先级：本机音乐库 → 用户自定义在线音频源
     * →（仅当手动开启）Openverse / Internet Archive。
     * 查到后自动附带 LRCLIB 同步歌词（若来源没带 lrc）。
     */
    fun searchAudio(title: String?, artist: String?): AudioHit? {
        val t = title?.trim().orEmpty()
        if (t.isEmpty()) return null
        val a = artist?.trim().orEmpty()

        findLocalAudio(t, a)?.let { return it }

        customAudioEndpoint()?.let { endpoint ->
            runCatching {
                val sep = if (endpoint.contains('?')) '&' else '?'
                val url = "$endpoint${sep}title=${enc(t)}&artist=${enc(a)}"
                val json = JSONObject(httpGet(url))
                val audio = json.optString("audioUrl")
                    .ifEmpty { json.optString("url") }
                    .ifEmpty { json.optString("audio") }
                if (audio.startsWith("http://", true) || audio.startsWith("https://", true) ||
                    audio.startsWith("content://", true)
                ) {
                    val lrc = json.optString("lrc").ifEmpty { json.optString("lyrics") }
                        .ifEmpty { fetchLyrics(t, a) }
                    return AudioHit(audio, "自定义在线音频源", lrc?.ifEmpty { null }, null)
                }
            }.onFailure { DiagLog.add("AUDIO", "自定义音频源异常 ${it.javaClass.simpleName}: ${it.message}") }
        }

        if (publicAudioSearchEnabled()) {
            runCatching { searchOpenverse(t, a) }.getOrNull()?.let { return it }
            runCatching { searchInternetArchive(t, a) }.getOrNull()?.let { return it }
        }
        return null
    }

    /**
     * 扫描 Android 共享媒体库（MediaStore），按歌名/歌手匹配用户自己的音频文件。
     * 30 秒内复用缓存，避免点歌时反复全表扫描；返回 content:// URI 可直接交给 VideoView/MediaPlayer。
     */
    private fun findLocalAudio(title: String, artist: String): AudioHit? {
        val tracks = runCatching { scanLocalAudio(force = false) }.getOrDefault(emptyList())
        if (tracks.isEmpty()) return null
        var best: LocalTrack? = null
        var bestScore = LOCAL_MATCH_SCORE
        for (track in tracks) {
            val score = scoreMatch(title, artist, track.title, track.artist)
                .coerceAtLeast(scoreMatch(title, artist, track.name, ""))
            if (score > bestScore) {
                bestScore = score
                best = track
            }
        }
        val hit = best ?: return null
        val lrc = fetchLyrics(title, artist)
        DiagLog.add("AUDIO", "命中本机音频 标题=$title 匹配=${hit.title} / ${hit.artist} 得分=${bestScore}")
        return AudioHit(
            "content://media/external/audio/media/${hit.id}",
            "本机音乐库",
            lrc?.ifEmpty { null },
            null,
        )
    }

    private fun scanLocalAudio(force: Boolean): List<LocalTrack> {
        val now = System.currentTimeMillis()
        if (!force && now - localScanAt < 30_000L) return localHits
        val resolver = ctx?.contentResolver ?: return emptyList()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DISPLAY_NAME,
        )
        val found = ArrayList<LocalTrack>()
        runCatching {
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Audio.Media.IS_MUSIC} != 0",
                null,
                null,
            )?.use { cursor: Cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Audio.Media._ID)
                val titleIdx = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val artistIdx = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val nameIdx = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    if (idIdx < 0) continue
                    found += LocalTrack(
                        id = cursor.getLong(idIdx),
                        title = if (titleIdx >= 0) cursor.getString(titleIdx).orEmpty() else "",
                        artist = if (artistIdx >= 0) cursor.getString(artistIdx).orEmpty() else "",
                        name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else "",
                    )
                }
            }
        }.onFailure { DiagLog.add("AUDIO", "扫描本机音乐库失败 ${it.javaClass.simpleName}: ${it.message}") }
        localHits = found
        localScanAt = now
        return found
    }

    /** Openverse（Creative Commons 开放音频索引，WordPress 社区维护，无需 Key）。 */
    private fun searchOpenverse(title: String, artist: String): AudioHit? {
        val q = if (artist.isEmpty()) title else "$title $artist"
        val json = JSONObject(httpGet("https://api.openverse.org/v1/audio/?q=${enc(q)}&page_size=10"))
        val results = json.optJSONArray("results") ?: return null
        var best: AudioHit? = null
        var bestScore = 0.0
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val url = item.optString("url")
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
            val name = item.optString("title").orEmpty()
            val creator = item.optString("creator").orEmpty()
            val score = scoreMatch(title, artist, name, creator)
            if (score > bestScore) {
                bestScore = score
                val license = item.optString("license").ifEmpty { item.optString("license_version") }
                best = AudioHit(url, "Openverse", fetchLyrics(title, artist), license.ifEmpty { null })
            }
        }
        return best?.takeIf { bestScore >= 0.55 }
    }

    /** Internet Archive（公共领域 / CC 音视频档案，完全开放）。 */
    private fun searchInternetArchive(title: String, artist: String): AudioHit? {
        val q = if (artist.isEmpty()) title else "$title $artist"
        val searchUrl = "https://archive.org/advancedsearch.php?q=${enc(q)}" +
            "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator&rows=5&output=json"
        val docs = JSONObject(httpGet(searchUrl)).optJSONObject("response")?.optJSONArray("docs") ?: return null
        var best: AudioHit? = null
        var bestScore = 0.0
        for (i in 0 until docs.length()) {
            val doc = docs.optJSONObject(i) ?: continue
            val id = doc.optString("identifier")
            if (id.isEmpty()) continue
            val score = scoreMatch(title, artist, doc.optString("title"), doc.optString("creator"))
            if (score <= bestScore || score < 0.55) continue
            val meta = JSONObject(httpGet("https://archive.org/metadata/${enc(id)}"))
            val files = meta.optJSONArray("files") ?: continue
            for (j in 0 until files.length()) {
                val f = files.optJSONObject(j) ?: continue
                val name = f.optString("name")
                val lower = name.lowercase()
                if (!lower.endsWith(".mp3") && !lower.endsWith(".m4a") &&
                    !lower.endsWith(".ogg") && !lower.endsWith(".flac")
                ) continue
                val url = "https://archive.org/download/${enc(id)}/${encPath(name)}"
                bestScore = score
                best = AudioHit(url, "Internet Archive", fetchLyrics(title, artist), "公共领域/CC")
                break
            }
        }
        return best
    }

    private fun extractLrc(json: JSONObject?): String? {
        if (json == null) return null
        val synced = json.optString("syncedLyrics").takeIf { it.isNotBlank() }
        val plain = json.optString("plainLyrics").takeIf { it.isNotBlank() }
        return synced ?: plain
    }

    /** 歌名/歌手匹配打分：兼顾中文整串包含与英文词重合，避免把无关 CC 音频当成本歌。 */
    private fun scoreMatch(title: String, artist: String, name: String, creator: String): Double {
        val n = norm(name)
        val t = norm(title)
        val c = norm(creator)
        val a = norm(artist)
        if (t.isEmpty() || n.isEmpty()) return 0.0
        val titleScore = when {
            n == t -> 1.0
            n.contains(t) || t.contains(n) -> 0.85
            else -> {
                val words = t.split(Regex("\\s+")).filter { it.length >= 2 }
                if (words.isEmpty()) 0.0 else words.count { n.contains(it) }.toDouble() / words.size * 0.7
            }
        }
        val artistScore = when {
            a.isEmpty() -> 0.15
            c.contains(a) || a.contains(c) -> 0.15
            else -> 0.0
        }
        return titleScore + artistScore
    }

    private fun norm(s: String): String = s.lowercase()
        .replace(Regex("[\\s_\\-–—()\\[\\]{}《》〈〉·.,!?，。！？、/\\\\:'\"\\u200b]+"), "")

    private fun cacheFile(key: String): File = File(AppPaths.root, "lyrics/$key.lrc")

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun encPath(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun httpGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.setRequestProperty("Accept", "application/json, text/plain, */*")
        conn.setRequestProperty("User-Agent", "MaidongKTV/1.6 (community public sources)")
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw java.io.IOException("HTTP $code")
            val stream = conn.inputStream ?: throw java.io.IOException("empty response")
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                val sb = StringBuilder()
                val buf = CharArray(4096)
                var n: Int
                while (reader.read(buf).also { n = it } >= 0 && sb.length < MAX_BYTES) {
                    sb.append(buf, 0, n)
                }
                return sb.toString()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun md5(s: String): String = MessageDigest.getInstance("MD5")
        .digest(s.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
