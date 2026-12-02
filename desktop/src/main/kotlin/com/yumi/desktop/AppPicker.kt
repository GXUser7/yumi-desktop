package com.yumi.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mydrop.vpn.shared.R
import com.yumi.desktop.model.RuleValidation
import com.yumi.desktop.platform.AppCatalog
import com.yumi.desktop.platform.DesktopApp
import com.yumi.desktop.platform.DesktopPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.KeyboardFocusManager
import java.awt.Window
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

/*
 * Choosing applications for split tunnelling: search, filter by running/selected, type any
 * process name directly, or browse for an executable as a last resort.
 */

private enum class AppPickerFilter { All, Running, Selected }

@Composable
fun AppPickerDialog(m: DesktopModel, selected: List<String>, onDone: (List<String>) -> Unit, onDismiss: () -> Unit) {
    var chosen by remember { mutableStateOf(selected) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(AppPickerFilter.All) }
    var apps by remember { mutableStateOf<List<DesktopApp>?>(null) }
    LaunchedEffect(Unit) { apps = m.discoverApps() }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val chosenKeys = remember(chosen) { chosen.map { it.lowercase() }.toSet() }

    val visible = remember(apps, query, filter, chosenKeys) {
        val all = apps.orEmpty()
        val byTab = when (filter) {
            AppPickerFilter.All -> all
            AppPickerFilter.Running -> all.filter { it.running }
            AppPickerFilter.Selected -> all.filter { it.process.lowercase() in chosenKeys }
        }
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) byTab else byTab.filter { needle in it.name.lowercase() || needle in it.process.lowercase() }
    }
    // What typing would add: the text as a process name, unless the catalog already has it.
    val typed = remember(query, apps) {
        runCatching { RuleValidation.application(query) }.getOrNull()
            ?.takeIf { query.isNotBlank() && apps.orEmpty().none { a -> a.process.equals(it, true) } }
    }
    fun toggle(process: String) {
        chosen = if (process.lowercase() in chosenKeys) chosen.filterNot { it.equals(process, true) } else chosen + process
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier
                .widthIn(max = 620.dp)
                .fillMaxWidth(0.92f)
                .heightIn(max = 680.dp)
                .testTag("app-picker-dialog"),
            shape = RoundedCornerShape(Radii.extraLargeIncreased),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Kicker(m.strings.get(R.string.routing_picker_kicker))
                    Text(m.strings.get(R.string.routing_apps_title), style = MaterialTheme.typography.displaySmall)
                }
                Box(
                    Modifier.onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.Enter && typed != null) {
                            toggle(typed)
                            query = ""
                            true
                        } else false
                    },
                ) {
                    GlassField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("app-picker-search"),
                        placeholder = m.strings.get(R.string.routing_picker_search),
                        leading = Icons.Rounded.Search,
                        singleLineHeight = 44.dp,
                        textStyle = MaterialTheme.typography.bodyMedium,
                        trailing = if (query.isNotEmpty()) {
                            {
                                PanelIconButton(
                                    Icons.Rounded.Close,
                                    m.strings.get(R.string.action_clear),
                                    size = 30.dp,
                                ) { query = "" }
                            }
                        } else null,
                    )
                }

                // Quick filter pills: All / Running / Selected
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PickerFilterChip(
                        label = m.strings.get(R.string.routing_picker_filter_all),
                        selected = filter == AppPickerFilter.All,
                        modifier = Modifier.testTag("app-picker-filter-all"),
                    ) { filter = AppPickerFilter.All }
                    PickerFilterChip(
                        label = m.strings.get(R.string.routing_picker_filter_running),
                        selected = filter == AppPickerFilter.Running,
                        modifier = Modifier.testTag("app-picker-filter-running"),
                    ) { filter = AppPickerFilter.Running }
                    PickerFilterChip(
                        label = m.strings.get(R.string.routing_picker_filter_selected, chosen.size),
                        selected = filter == AppPickerFilter.Selected,
                        modifier = Modifier.testTag("app-picker-filter-selected"),
                    ) { filter = AppPickerFilter.Selected }
                    Spacer(Modifier.weight(1f))
                    if (chosen.isNotEmpty()) {
                        TextButton(
                            onClick = { chosen = emptyList() },
                            modifier = Modifier.testTag("app-picker-clear-all"),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(m.strings.get(R.string.routing_picker_clear), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }

                if (typed != null) {
                    PickerRow(
                        icon = null,
                        title = m.strings.get(R.string.routing_picker_add_custom_title, typed),
                        subtitle = m.strings.get(R.string.routing_picker_add_custom_hint),
                        checked = typed.lowercase() in chosenKeys,
                        leading = Icons.Rounded.Add,
                    ) { toggle(typed); query = "" }
                }

                Box(Modifier.weight(1f, fill = false).heightIn(min = 140.dp)) {
                    val list = rememberLazyListState()
                    when (val found = apps) {
                        null -> Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.Center) {
                            LoadingIndicator(color = MaterialTheme.colorScheme.primary)
                        }
                        else -> LazyColumn(
                            state = list,
                            modifier = Modifier.fillMaxWidth().padding(end = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            // Manually added entries not present in the catalog remain toggleable here.
                            val needle = query.trim().lowercase()
                            val loose = chosen.filter { c ->
                                found.none { it.process.equals(c, true) } &&
                                    (filter != AppPickerFilter.Running) &&
                                    (needle.isEmpty() || needle in c.lowercase() || needle in AppCatalog.prettify(c).lowercase())
                            }
                            if (loose.isNotEmpty()) {
                                item(key = "hdr-loose") {
                                    Kicker(m.strings.get(R.string.routing_picker_section_manual), Modifier.padding(top = 4.dp, bottom = 4.dp))
                                }
                                items(loose, key = { "loose-${it.lowercase()}" }) { process ->
                                    PickerRow(
                                        icon = null,
                                        title = AppCatalog.prettify(process),
                                        subtitle = process,
                                        checked = true,
                                        leading = Icons.Rounded.Terminal,
                                    ) { toggle(process) }
                                }
                            }
                            val running = visible.filter { it.running }
                            val installed = visible.filter { !it.running }
                            if (running.isNotEmpty()) {
                                item(key = "hdr-running") {
                                    Kicker(m.strings.get(R.string.routing_picker_section_running), Modifier.padding(top = 8.dp, bottom = 4.dp))
                                }
                                items(running, key = { "run-${it.process.lowercase()}" }) { app ->
                                    PickerRow(
                                        icon = rememberAppIcon(app.path),
                                        title = app.name,
                                        subtitle = app.process,
                                        checked = app.process.lowercase() in chosenKeys,
                                    ) { toggle(app.process) }
                                }
                            }
                            if (installed.isNotEmpty()) {
                                item(key = "hdr-installed") {
                                    Kicker(m.strings.get(R.string.routing_picker_section_installed), Modifier.padding(top = 8.dp, bottom = 4.dp))
                                }
                                items(installed, key = { "inst-${it.process.lowercase()}" }) { app ->
                                    PickerRow(
                                        icon = rememberAppIcon(app.path),
                                        title = app.name,
                                        subtitle = app.process,
                                        checked = app.process.lowercase() in chosenKeys,
                                    ) { toggle(app.process) }
                                }
                            }
                            if (visible.isEmpty() && loose.isEmpty() && typed == null) {
                                item(key = "empty") {
                                    Text(
                                        m.strings.get(R.string.routing_picker_empty),
                                        Modifier.padding(16.dp),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(onClick = {
                        val chooser = JFileChooser()
                        if (DesktopPlatform.isWindows) {
                            chooser.fileFilter = FileNameExtensionFilter(m.strings.get(R.string.routing_picker_browse_filter), "exe")
                        } else {
                            chooser.fileSelectionMode = JFileChooser.FILES_AND_DIRECTORIES
                        }
                        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
                            ?: Window.getWindows().firstOrNull { it.isActive }
                            ?: Window.getWindows().firstOrNull { it.isShowing }
                        if (chooser.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) {
                            runCatching { RuleValidation.application(chooser.selectedFile.name) }.getOrNull()?.let { name ->
                                if (name.lowercase() !in chosenKeys) chosen = chosen + name
                            }
                        }
                    }) {
                        Icon(Icons.Rounded.FolderOpen, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(m.strings.get(R.string.routing_picker_browse))
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        m.strings.get(R.string.routing_picker_selected_count, chosen.size),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onDismiss) { Text(m.strings.get(R.string.action_cancel)) }
                    AccentButton(m.strings.get(R.string.routing_picker_done), Modifier.testTag("app-picker-done")) { onDone(chosen) }
                }
            }
        }
    }
}

@Composable
private fun PickerFilterChip(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val scheme = MaterialTheme.colorScheme
    val bg by animateColorAsState(
        if (selected) scheme.primaryContainer else scheme.onSurface.copy(alpha = 0.06f),
        colorTween(),
        label = "picker-chip-bg",
    )
    val fg by animateColorAsState(
        if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
        colorTween(),
        label = "picker-chip-fg",
    )
    val ring by animateColorAsState(
        if (selected) scheme.primary.copy(alpha = 0.6f) else Color.Transparent,
        colorTween(),
        label = "picker-chip-ring",
    )
    Box(
        modifier
            .semantics { this.selected = selected }
            .pressMorph(interaction)
            .clip(PillShape)
            .background(bg)
            .border(BorderStroke(1.dp, ring), PillShape)
            .clickable(interaction, indication = null, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = fg, maxLines = 1)
    }
}

@Composable
private fun PickerRow(
    icon: ImageBitmap?,
    title: String,
    subtitle: String,
    checked: Boolean,
    leading: androidx.compose.ui.graphics.vector.ImageVector = Icons.Rounded.Apps,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val scheme = MaterialTheme.colorScheme
    val container by animateColorAsState(
        when {
            checked -> scheme.primaryContainer.copy(alpha = if (isLightTheme()) 0.85f else 0.65f)
            hovered -> scheme.onSurface.copy(alpha = 0.06f)
            else -> Color.Transparent
        },
        colorTween(),
        label = "picker-row",
    )
    val ring by animateColorAsState(
        if (checked) scheme.primary.copy(alpha = 0.65f) else Color.Transparent,
        colorTween(),
        label = "picker-row-ring",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .pressMorph(interaction)
            .clip(RowShape)
            .background(container)
            .border(BorderStroke(1.5.dp, ring), RowShape)
            .hoverable(interaction)
            .clickable(interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AppIcon(icon, leading)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Checkbox(checked, { onClick() })
    }
}

/** The program's icon on a soft plate, or a generic one where the program has none to give. */
@Composable
fun AppIcon(
    icon: ImageBitmap?,
    fallback: androidx.compose.ui.graphics.vector.ImageVector = Icons.Rounded.Apps,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
) {
    val corner = if (size <= 36.dp) 11.dp else 12.dp
    val imageSize = (size.value * 0.7f).dp
    val fallbackSize = (size.value * 0.54f).dp
    Box(
        modifier.size(size).clip(RoundedCornerShape(corner)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) Image(icon, null, Modifier.size(imageSize))
        else Icon(fallback, null, Modifier.size(fallbackSize), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal object AppIconCache {
    private const val MAX_ENTRIES = 256
    private val missing = Any()
    private val entries = object : LinkedHashMap<String, Any>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any>): Boolean = size > MAX_ENTRIES
    }

    fun get(path: String): Pair<Boolean, ImageBitmap?> = synchronized(this) {
        when (val cached = entries[path]) {
            null -> false to null
            missing -> true to null
            else -> true to (cached as ImageBitmap)
        }
    }

    fun put(path: String, bitmap: ImageBitmap?) = synchronized(this) {
        entries[path] = bitmap ?: missing
    }

    fun clear() = synchronized(this) { entries.clear() }
}

/** The icon Explorer shows for [path], loaded off the UI thread and cached in an LRU map. */
@Composable
fun rememberAppIcon(path: String?): ImageBitmap? =
    rememberAppIcon(path) { target -> AppCatalog.icon(target, 32)?.toComposeImageBitmap() }

@Composable
internal fun rememberAppIcon(path: String?, load: suspend (String) -> ImageBitmap?): ImageBitmap? {
    val cached = remember(path) { if (path.isNullOrBlank()) true to null else AppIconCache.get(path) }
    var icon by remember(path) { mutableStateOf(cached.second) }
    LaunchedEffect(path) {
        if (!path.isNullOrBlank() && !cached.first) {
            val existing = AppIconCache.get(path)
            if (existing.first) {
                icon = existing.second
                return@LaunchedEffect
            }
            val loaded = withContext(Dispatchers.IO) { load(path) }
            AppIconCache.put(path, loaded)
            icon = loaded
        }
    }
    return icon
}
