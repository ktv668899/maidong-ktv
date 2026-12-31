package com.local.ktv

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 本地诊断日志（内存环形缓冲）。
 *
 * 用途：点歌取址 / 下载失败时，把关键步骤（JS 桥状态、每个歌曲源的 i.php/do.php 结果、
 * CDN 响应码、okdownload 结束原因）留在内存，弹窗直接给用户截图，不必连 adb 或翻远程日志。
 *
 * 所有 [MiliLog] 上报的内容都会同步进这里（见 MiliLog.enqueue），因此 JS 侧日志
 * （`JS ...`）、原生取址（`NATIVE-SONG ...`）、网络错误（`NET-ERR` / `RAW-ERR` / `HTTP-xxx`）
 * 都能在弹窗里看到。
 */
object DiagLog {
    private const val MAX_ENTRIES = 400
    private val entries = ArrayDeque<String>()
    private val lock = Any()

    fun add(tag: String, message: String) {
        val flat = message.replace(Regex("[\\r\\n]+"), " ").trim().take(400)
        if (flat.isEmpty()) return
        val line = "${time()} [$tag] $flat"
        synchronized(lock) {
            entries.addLast(line)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
        }
    }

    /** 取最近 [maxLines] 条，按时间顺序拼接。 */
    fun dump(maxLines: Int = 80): String = synchronized(lock) {
        entries.toList().takeLast(maxLines).joinToString("\n")
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    private fun time(): String =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date())
}
