package com.mydrop.vpn.data

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Application diagnostic log: keeps a rolling in-memory buffer and optionally persists to a
 * rotating file (`app.log` / `app.log.1`). Subscription URLs and proxy URIs are always redacted.
 */
class LogRepository(
    private val strings: Strings = Strings(),
    private val logFile: File? = null,
) {
    private val lock = Any()
    private val timestamps = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val lines = MutableStateFlow(loadInitialLines(logFile))
    val entries = lines.asStateFlow()

    fun info(message: String) = append("I", sanitizeTraceMessage(message))
    fun info(id: Int, vararg args: Any) = append("I", formatResource(id, args))
    fun warn(id: Int, vararg args: Any) = append("W", formatResource(id, args))
    fun debug(id: Int, vararg args: Any) = append("D", formatResource(id, args))

    /** Structured non-sensitive diagnostic trace shown in the App logs dialog and copied on demand. */
    fun trace(tag: String, message: String) {
        val sanitized = sanitizeTraceMessage(message)
        RuntimeLog.i(tag, sanitized)
        append("T/$tag", sanitized)
    }

    private fun formatResource(id: Int, args: Array<out Any>): String {
        val formatted = runCatching { strings.get(id, *args) }.getOrElse { "Event $id" }
        return sanitizeTraceMessage(formatted)
    }

    private fun append(level: String, message: String) {
        val clean = message.replace('\r', ' ').replace('\n', ' ').trim()
        val entry = synchronized(lock) {
            val stamp = timestamps.format(Date())
            val line = "$stamp $level: $clean"
            persistLineLocked(line)
            line
        }
        lines.update { (it + entry).takeLast(MAX_ENTRIES) }
    }

    private fun persistLineLocked(line: String) {
        val file = logFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            if (file.isFile && file.length() >= MAX_FILE_BYTES) {
                val backup = File(file.parentFile, file.name + ".1")
                if (backup.exists()) backup.delete()
                file.renameTo(backup)
            }
            FileOutputStream(file, true).use { out ->
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
            }
        }
    }

    private companion object {
        const val MAX_ENTRIES = 2_000
        const val MAX_FILE_BYTES = 512L * 1024L
        const val INITIAL_READ_TAIL_BYTES = 256L * 1024L
        val URL_PATTERN = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        val PROXY_URI_PATTERN = Regex(
            """(?:vless|vmess|trojan|ssr?|hysteria2?|hy2|wireguard|wg|tuic|socks5?)://\S+""",
            RegexOption.IGNORE_CASE,
        )

        fun sanitizeTraceMessage(raw: String): String {
            val withoutUrls = URL_PATTERN.replace(raw, "[redacted-url]")
            return PROXY_URI_PATTERN.replace(withoutUrls, "[redacted-uri]")
        }

        fun loadInitialLines(file: File?): List<String> {
            if (file == null || !file.isFile) return emptyList()
            return runCatching {
                val size = file.length()
                if (size <= 0L) return emptyList()
                val offset = (size - INITIAL_READ_TAIL_BYTES).coerceAtLeast(0L)
                val len = (size - offset).toInt()
                val buf = ByteArray(len)
                RandomAccessFile(file, "r").use { raf ->
                    if (offset > 0L) raf.seek(offset)
                    raf.readFully(buf)
                }
                val start = if (offset > 0L) {
                    val nl = buf.indexOf('\n'.code.toByte())
                    if (nl >= 0 && nl + 1 < buf.size) nl + 1 else 0
                } else 0
                String(buf, start, buf.size - start, Charsets.UTF_8)
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .toList()
                    .takeLast(MAX_ENTRIES)
            }.getOrDefault(emptyList())
        }
    }
}

internal object RuntimeLog {
    fun i(tag: String, message: String) = Unit
    fun w(tag: String, message: String, error: Throwable? = null) = Unit
}
