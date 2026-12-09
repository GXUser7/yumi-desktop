package com.mydrop.vpn.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Diagnostics stay in memory; subscription URLs, node names and exception bodies are not logged. */
class LogRepository(private val strings: Strings = Strings()) {
    private val lock = Any()
    private val timestamps = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val lines = MutableStateFlow<List<String>>(emptyList())
    val entries = lines.asStateFlow()
    fun info(message: String) = append("Info", "Operation completed")
    fun info(id: Int, vararg args: Any) = append("Info", "Event $id")
    fun warn(id: Int, vararg args: Any) = append("Warning", "Event $id")
    fun debug(id: Int, vararg args: Any) = append("Debug", "Event $id")
    /** Structured non-sensitive diagnostic trace shown in the App logs dialog and copied on demand. */
    fun trace(tag: String, message: String) {
        val sanitized = sanitizeTraceMessage(message)
        RuntimeLog.i(tag, sanitized)
        append("T/$tag", sanitized)
    }
    private fun append(level: String, message: String) {
        val stamp = synchronized(lock) { timestamps.format(Date()) }
        lines.update { (it + "$stamp $level: $message").takeLast(MAX_ENTRIES) }
    }

    private companion object {
        const val MAX_ENTRIES = 1_000
        val URL_PATTERN = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        val PROXY_URI_PATTERN = Regex(
            """(?:vless|vmess|trojan|ssr?|hysteria2?|hy2|wireguard|wg|tuic|socks5?)://\S+""",
            RegexOption.IGNORE_CASE,
        )

        fun sanitizeTraceMessage(raw: String): String {
            val withoutUrls = URL_PATTERN.replace(raw, "[redacted-url]")
            return PROXY_URI_PATTERN.replace(withoutUrls, "[redacted-uri]")
        }
    }
}

internal object RuntimeLog {
    fun i(tag: String, message: String) = Unit
    fun w(tag: String, message: String, error: Throwable? = null) = Unit
}
