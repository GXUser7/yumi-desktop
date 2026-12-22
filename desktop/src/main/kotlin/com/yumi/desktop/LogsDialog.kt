package com.yumi.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.mydrop.vpn.shared.R
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

private enum class LogSource { All, App, Service }

private val ISO_STAMP = Regex("""^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})\s+(.*)$""")
private val LEGACY_TIME_STAMP = Regex("""^(\d{2}:\d{2}:\d{2}\.\d{3})\s+(.*)$""")
private val SESSION_HEADER = Regex("""^---\s*(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2}:\d{2})(?:\.(\d+))?.*---\s*$""")
private val WORKER_STDERR_STAMP = Regex("""^(\d{4})/(\d{2})/(\d{2}) (\d{2}:\d{2}:\d{2})\s+(.*)$""")

private data class MergedLogLine(
    val sortKey: String,
    val seq: Int,
    val text: String,
)

/**
 * Merges application logs and service/worker logs into a single chronological timeline.
 * Lines with ISO timestamps sort accurately across both processes; untimestamped stderr lines
 * remain attached to their preceding session header or log entry.
 */
internal fun mergeDiagnosticLogs(appEntries: List<String>, serviceRaw: String): List<String> {
    val merged = ArrayList<MergedLogLine>(appEntries.size + 128)
    var seq = 0

    for (raw in appEntries) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val iso = ISO_STAMP.matchEntire(line)
        val sortKey = when {
            iso != null -> iso.groupValues[1]
            else -> LEGACY_TIME_STAMP.matchEntire(line)?.let { "9999-99-99 ${it.groupValues[1]}" } ?: "9999-99-99 99:99:99.999"
        }
        val formatted = if (iso != null) {
            "${iso.groupValues[1]} [app] ${iso.groupValues[2]}"
        } else {
            "[app] $line"
        }
        merged.add(MergedLogLine(sortKey = sortKey, seq = seq++, text = formatted))
    }

    var currentServiceStamp = "0000-00-00 00:00:00.000"
    for (raw in serviceRaw.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val header = SESSION_HEADER.matchEntire(line)
        if (header != null) {
            val ms = header.groupValues[3].take(3).padEnd(3, '0')
            currentServiceStamp = "${header.groupValues[1]} ${header.groupValues[2]}.$ms"
            merged.add(MergedLogLine(sortKey = currentServiceStamp, seq = seq++, text = "$currentServiceStamp [worker] --- session ---"))
            continue
        }
        val iso = ISO_STAMP.matchEntire(line)
        if (iso != null) {
            currentServiceStamp = iso.groupValues[1]
            val body = iso.groupValues[2]
            val formatted = if (body.startsWith("[service]") || body.startsWith("[worker]")) line else "${iso.groupValues[1]} [service] $body"
            merged.add(MergedLogLine(sortKey = currentServiceStamp, seq = seq++, text = formatted))
            continue
        }
        val stderr = WORKER_STDERR_STAMP.matchEntire(line)
        if (stderr != null) {
            currentServiceStamp = "${stderr.groupValues[1]}-${stderr.groupValues[2]}-${stderr.groupValues[3]} ${stderr.groupValues[4]}.000"
            merged.add(MergedLogLine(sortKey = currentServiceStamp, seq = seq++, text = "$currentServiceStamp [worker] ${stderr.groupValues[5]}"))
            continue
        }
        merged.add(MergedLogLine(sortKey = currentServiceStamp, seq = seq++, text = "$currentServiceStamp [service] $line"))
    }

    return merged
        .sortedWith(compareBy<MergedLogLine> { it.sortKey }.thenBy { it.seq })
        .map { it.text }
}

@Composable
internal fun LogsDialog(m: DesktopModel, onClose: () -> Unit) {
    val s = m.strings
    val appEntries by m.logs.entries.collectAsState()
    val serviceLogs by m.serviceLogs.collectAsState()
    val refreshing by m.serviceLogsRefreshing.collectAsState()
    var source by remember { mutableStateOf(LogSource.All) }
    var copiedNotice by remember { mutableStateOf(false) }
    var savedNotice by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) { m.refreshServiceLogs() }

    val lines = remember(source, appEntries, serviceLogs) {
        when (source) {
            LogSource.All -> mergeDiagnosticLogs(appEntries, serviceLogs)
            LogSource.App -> appEntries
            LogSource.Service -> serviceLogs.lineSequence().filter { it.isNotBlank() }.toList()
        }
    }

    LaunchedEffect(source, lines.size) {
        if (lines.isNotEmpty()) {
            listState.scrollToItem(lines.lastIndex)
        }
    }

    fun exportContent(): String {
        val header = m.diagnosticLogHeader()
        val body = lines.joinToString("\n")
        return if (body.isEmpty()) header else "$header\n\n$body"
    }

    Dialog(onDismissRequest = onClose) {
        GlassPanel(
            Modifier
                .widthIn(min = 600.dp, max = 820.dp)
                .heightIn(min = 440.dp, max = 680.dp),
        ) {
            Column(
                Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        SectionTitle(s.get(R.string.logs_title))
                        Text(
                            savedNotice ?: s.get(R.string.settings_logs_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    QuietButton(
                        if (refreshing) "…" else s.get(R.string.logs_refresh),
                        icon = Icons.Rounded.Refresh,
                        enabled = !refreshing,
                    ) {
                        savedNotice = null
                        m.refreshServiceLogs()
                    }
                    QuietButton(
                        if (copiedNotice) m.text("Скопировано", "Copied") else s.get(R.string.action_copy_logs),
                        icon = Icons.Rounded.ContentCopy,
                        enabled = lines.isNotEmpty(),
                    ) {
                        val content = exportContent()
                        if (content.isNotEmpty()) {
                            runCatching {
                                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(content), null)
                                copiedNotice = true
                                savedNotice = null
                            }
                        }
                    }
                    QuietButton(
                        m.text("Сохранить", "Save"),
                        icon = Icons.Rounded.Download,
                        enabled = lines.isNotEmpty(),
                    ) {
                        val file = m.exportDiagnosticLogs(exportContent())
                        savedNotice = if (file != null) {
                            m.text("Сохранено: ${file.name}", "Saved: ${file.name}")
                        } else {
                            m.text("Не удалось сохранить файл логов.", "Could not save log file.")
                        }
                    }
                    PanelIconButton(Icons.Rounded.Close, s.get(R.string.action_close), size = 40.dp, onClick = onClose)
                }

                ChoiceRow(
                    label = null,
                    options = LogSource.entries,
                    selected = source,
                    text = {
                        when (it) {
                            LogSource.All -> m.text("Все", "All")
                            LogSource.App -> s.get(R.string.logs_source_app)
                            LogSource.Service -> s.get(R.string.logs_source_service)
                        }
                    },
                    onSelect = {
                        source = it
                        copiedNotice = false
                        savedNotice = null
                        if (it != LogSource.App) m.refreshServiceLogs()
                    },
                )

                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(380.dp)
                        .clip(RowShape)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
                        .padding(14.dp),
                ) {
                    if (lines.isEmpty()) {
                        Text(
                            s.get(R.string.logs_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    } else {
                        SelectionContainer(Modifier.fillMaxSize()) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                items(lines) { line ->
                                    Text(
                                        line,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
