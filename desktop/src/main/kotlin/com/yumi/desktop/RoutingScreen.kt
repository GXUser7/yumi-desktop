package com.yumi.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.automirrored.rounded.Rule
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CustomRules
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.ui.theme.LocalSemanticColors
import com.mydrop.vpn.ui.theme.MonoStyle
import com.yumi.desktop.model.DesktopSettings
import com.yumi.desktop.model.RuleValidation
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.model.SplitMode
import com.yumi.desktop.platform.AppCatalog
import com.yumi.desktop.platform.DesktopApp

/* ── Rule parsing & editing helpers (pure, unit-tested) ───────────────────────────────────── */

internal sealed interface SiteRule {
    val value: String
    val key: String

    data class Domain(override val value: String) : SiteRule {
        override val key: String get() = "d:$value"
    }

    data class Network(override val value: String) : SiteRule {
        override val key: String get() = "n:$value"
        val isSubnet: Boolean get() = '/' in value
    }
}

internal enum class SiteFilter { All, Domains, Networks }

internal data class SiteBatchResult(
    val nextDomains: List<String>,
    val nextNetworks: List<String>,
    val addedCount: Int,
    val duplicates: List<String>,
    val invalidTokens: List<String>,
)

internal sealed interface SiteEditResult {
    data class Success(val nextDomains: List<String>, val nextNetworks: List<String>) : SiteEditResult
    data object Unchanged : SiteEditResult
    data class Duplicate(val value: String) : SiteEditResult
    data class Invalid(val token: String) : SiteEditResult
}

internal sealed interface BulkSitesResult {
    data class Success(val domains: List<String>, val networks: List<String>) : BulkSitesResult
    data class Error(val lineNumber: Int, val token: String) : BulkSitesResult
}

internal object RoutingRuleParser {
    private val chunkSplitRegex = Regex("[\\r\\n,;]+")
    private val whitespaceRegex = Regex("\\s+")

    /** Classifies a single trimmed entry as a network (IP/CIDR) first, then as a domain. */
    fun parseSingle(raw: String): SiteRule? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        runCatching { RuleValidation.network(trimmed) }.getOrNull()?.let { return SiteRule.Network(it) }
        runCatching { RuleValidation.domain(trimmed) }.getOrNull()?.let { return SiteRule.Domain(it) }
        return null
    }

    /**
     * Parses one or many domains/IPs/subnets pasted into the quick-add bar.
     * Supports newline, comma, semicolon, and space-separated batches while keeping
     * spaced CIDR expressions like `10.0.0.0 / 24` intact.
     */
    fun parseBatch(
        raw: String,
        existingDomains: List<String>,
        existingNetworks: List<String>,
    ): SiteBatchResult {
        val domainSet = existingDomains.mapTo(LinkedHashSet()) { it.lowercase() }
        val networkSet = existingNetworks.mapTo(LinkedHashSet()) { it.lowercase() }
        val addedDomains = mutableListOf<String>()
        val addedNetworks = mutableListOf<String>()
        val duplicates = mutableListOf<String>()
        val invalid = mutableListOf<String>()

        fun accept(token: String) {
            when (val parsed = parseSingle(token)) {
                is SiteRule.Domain -> {
                    if (domainSet.add(parsed.value.lowercase())) addedDomains += parsed.value
                    else duplicates += parsed.value
                }
                is SiteRule.Network -> {
                    if (networkSet.add(parsed.value.lowercase())) addedNetworks += parsed.value
                    else duplicates += parsed.value
                }
                null -> invalid += token
            }
        }

        for (rawChunk in raw.split(chunkSplitRegex)) {
            val chunk = rawChunk.trim()
            if (chunk.isEmpty()) continue
            if (parseSingle(chunk) != null) {
                accept(chunk)
            } else if (chunk.any(Char::isWhitespace)) {
                for (piece in chunk.split(whitespaceRegex)) {
                    val token = piece.trim()
                    if (token.isNotEmpty()) accept(token)
                }
            } else {
                invalid += chunk
            }
        }

        return SiteBatchResult(
            nextDomains = existingDomains + addedDomains,
            nextNetworks = existingNetworks + addedNetworks,
            addedCount = addedDomains.size + addedNetworks.size,
            duplicates = duplicates,
            invalidTokens = invalid,
        )
    }

    /** Replaces [old] with [newRaw], allowing seamless edits across domain and IP/CIDR kinds. */
    fun replace(
        old: SiteRule,
        newRaw: String,
        existingDomains: List<String>,
        existingNetworks: List<String>,
    ): SiteEditResult {
        val trimmed = newRaw.trim()
        val parsed = parseSingle(trimmed) ?: return SiteEditResult.Invalid(trimmed)
        if (parsed == old) return SiteEditResult.Unchanged

        val domains = existingDomains.toMutableList()
        val networks = existingNetworks.toMutableList()
        val oldIndex = when (old) {
            is SiteRule.Domain -> domains.indexOfFirst { it.equals(old.value, ignoreCase = true) }
            is SiteRule.Network -> networks.indexOfFirst { it.equals(old.value, ignoreCase = true) }
        }
        when (old) {
            is SiteRule.Domain -> if (oldIndex >= 0) domains.removeAt(oldIndex)
            is SiteRule.Network -> if (oldIndex >= 0) networks.removeAt(oldIndex)
        }

        return when (parsed) {
            is SiteRule.Domain -> {
                if (domains.any { it.equals(parsed.value, ignoreCase = true) }) {
                    SiteEditResult.Duplicate(parsed.value)
                } else {
                    if (old is SiteRule.Domain && oldIndex in 0..domains.size) domains.add(oldIndex, parsed.value)
                    else domains.add(parsed.value)
                    SiteEditResult.Success(domains, networks)
                }
            }
            is SiteRule.Network -> {
                if (networks.any { it.equals(parsed.value, ignoreCase = true) }) {
                    SiteEditResult.Duplicate(parsed.value)
                } else {
                    if (old is SiteRule.Network && oldIndex in 0..networks.size) networks.add(oldIndex, parsed.value)
                    else networks.add(parsed.value)
                    SiteEditResult.Success(domains, networks)
                }
            }
        }
    }

    /** Validates a bulk multiline list, returning the first offending line number if any entry is bad. */
    fun parseBulk(raw: String): BulkSitesResult {
        val domains = LinkedHashMap<String, String>()
        val networks = LinkedHashMap<String, String>()
        raw.lines().forEachIndexed { index, line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEachIndexed
            when (val parsed = parseSingle(trimmed)) {
                is SiteRule.Domain -> domains.putIfAbsent(parsed.value.lowercase(), parsed.value)
                is SiteRule.Network -> networks.putIfAbsent(parsed.value.lowercase(), parsed.value)
                null -> return BulkSitesResult.Error(index + 1, trimmed)
            }
        }
        return BulkSitesResult.Success(domains.values.toList(), networks.values.toList())
    }
}

/* ── Main Split Tunneling screen ──────────────────────────────────────────────────────────── */

internal enum class SitesPanelTab { ModeSites, CustomRules }

internal val LocalInitialRoutingTab = staticCompositionLocalOf { SitesPanelTab.ModeSites }

@Composable
internal fun RoutingPage(m: DesktopModel) {
    val current by m.desktop.state.collectAsState()
    val settings by m.settings.settings.collectAsState()
    val status by m.collectUiStatus()
    val known by m.knownApps.collectAsState()
    val initialTab = LocalInitialRoutingTab.current
    var rightTab by remember(initialTab) { mutableStateOf(initialTab) }
    var picking by remember { mutableStateOf(false) }
    var bulkEditing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { if (known.isEmpty()) m.discoverApps() }
    LaunchedEffect(current.splitMode) {
        picking = false
        bulkEditing = false
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = LocalCompactLayout.current
        val twoColumn = !compact && maxWidth >= 780.dp && maxHeight >= 560.dp

        if (twoColumn) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                RoutingHeaderIsland(m, current, settings, compact = false)
                AutoBypassBar(m, current, settings, status)
                Row(
                    Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AppsRulePanel(
                        m = m,
                        current = current,
                        known = known,
                        useLazy = true,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        onOpenPicker = { picking = true },
                    )
                    SitesAndRulesPanel(
                        m = m,
                        current = current,
                        settings = settings,
                        activeTab = rightTab,
                        onSelectTab = { rightTab = it },
                        useLazy = true,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        onOpenBulk = { bulkEditing = true },
                    )
                }
            }
        } else {
            val scroll = rememberScrollState()
            Box(Modifier.fillMaxSize()) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(scroll)
                        .padding(end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    RoutingHeaderIsland(m, current, settings, compact = compact)
                    AutoBypassBar(m, current, settings, status)
                    AppsRulePanel(
                        m = m,
                        current = current,
                        known = known,
                        useLazy = false,
                        modifier = Modifier.fillMaxWidth(),
                        onOpenPicker = { picking = true },
                    )
                    SitesAndRulesPanel(
                        m = m,
                        current = current,
                        settings = settings,
                        activeTab = rightTab,
                        onSelectTab = { rightTab = it },
                        useLazy = false,
                        modifier = Modifier.fillMaxWidth(),
                        onOpenBulk = { bulkEditing = true },
                    )
                }
                VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
    }

    if (picking) {
        AppPickerDialog(
            m = m,
            selected = current.applications,
            onDone = { chosen ->
                picking = false
                if (chosen != current.applications) {
                    m.changeDesktop({ it.updateActiveRules { r -> r.copy(applications = chosen) } })
                }
            },
            onDismiss = { picking = false },
        )
    }

    if (bulkEditing) {
        BulkSitesDialog(
            m = m,
            domains = current.domains,
            networks = current.networks,
            onSave = { nextDomains, nextNetworks ->
                bulkEditing = false
                if (nextDomains != current.domains || nextNetworks != current.networks) {
                    m.changeDesktop({ it.updateActiveRules { r -> r.copy(domains = nextDomains, networks = nextNetworks) } })
                }
            },
            onDismiss = { bulkEditing = false },
        )
    }
}

/* ── Top Header Island with active summary & mode switcher ────────────────────────────────── */

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoutingHeaderIsland(
    m: DesktopModel,
    current: DesktopSettings,
    settings: AppSettings,
    compact: Boolean,
) {
    val totalActiveRules = current.activeRules().activeRuleCount
    val customCount = settings.customRules.size
    val exceptSavedCount = current.rulesFor(SplitMode.ExceptSelected).ruleCount
    val onlySavedCount = current.rulesFor(SplitMode.OnlySelected).ruleCount
    val summaryText = remember(current.splitMode, totalActiveRules, customCount, m.strings.russian) {
        val base = when (current.splitMode) {
            SplitMode.ExceptSelected -> if (totalActiveRules == 0) {
                m.strings.get(R.string.routing_summary_all_vpn)
            } else {
                m.strings.get(R.string.routing_summary_except_rules, m.strings.plural(R.plurals.routing_rules_count, totalActiveRules))
            }
            SplitMode.OnlySelected -> if (totalActiveRules == 0) {
                m.strings.get(R.string.routing_summary_all_direct)
            } else {
                m.strings.get(R.string.routing_summary_only_rules, m.strings.plural(R.plurals.routing_rules_count, totalActiveRules))
            }
        }
        if (customCount > 0) m.strings.get(R.string.routing_summary_with_custom, base, customCount) else base
    }
    val hasActiveRules = totalActiveRules > 0 || customCount > 0
    val kickerText = m.strings.get(
        if (current.splitMode == SplitMode.ExceptSelected) R.string.routing_kicker_except
        else R.string.routing_kicker_only,
    )
    val headerModifier = if (compact) {
        Modifier.fillMaxWidth().testTag("page-header").glass(PanelShape, glassTint()).padding(14.dp)
    } else {
        Modifier.fillMaxWidth().height(pageHeaderHeight()).testTag("page-header").glass(PanelShape, glassTint())
            .padding(horizontal = 22.dp, vertical = 16.dp)
    }

    BoxWithConstraints(headerModifier) {
        val narrowHeader = compact || maxWidth < 620.dp
        val titleStyle = when {
            compact -> pagePosterStyle(compact = true)
            maxWidth < 780.dp -> MaterialTheme.typography.displaySmall.copy(fontSize = 30.sp, lineHeight = 36.sp)
            else -> pagePosterStyle(compact = false, tight = true)
        }
        Column(
            Modifier.fillMaxWidth().then(if (!compact) Modifier.fillMaxHeight() else Modifier),
            verticalArrangement = if (compact) Arrangement.spacedBy(10.dp) else Arrangement.SpaceBetween,
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Kicker(kickerText)
                    Text(
                        m.strings.get(R.string.routing_page_title),
                        Modifier.testTag("page-title"),
                        style = titleStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!narrowHeader) {
                    SummaryAndPriorityRow(m, summaryText, hasActiveRules = hasActiveRules)
                } else {
                    PriorityTooltipButton(m)
                }
            }
            if (narrowHeader) {
                ActiveSummaryPill(summaryText, hasActiveRules = hasActiveRules)
            }
            ModeSegmentedControl(
                m = m,
                mode = current.splitMode,
                exceptCount = exceptSavedCount,
                onlyCount = onlySavedCount,
                compact = compact,
                onSelect = { chosen ->
                    if (chosen != current.splitMode) m.changeDesktop({ it.withSplitMode(chosen) })
                },
            )
        }
    }
}

@Composable
private fun SummaryAndPriorityRow(m: DesktopModel, summaryText: String, hasActiveRules: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActiveSummaryPill(summaryText, hasActiveRules)
        PriorityTooltipButton(m)
    }
}

@Composable
private fun ActiveSummaryPill(text: String, hasActiveRules: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val container = if (hasActiveRules) {
        scheme.primaryContainer.copy(alpha = if (light) 0.78f else 0.62f)
    } else {
        scheme.onSurface.copy(alpha = if (light) 0.06f else 0.08f)
    }
    val contentColor = if (hasActiveRules) scheme.onPrimaryContainer else scheme.onSurfaceVariant
    Row(
        Modifier
            .testTag("routing-summary-pill")
            .clip(PillShape)
            .background(container)
            .padding(horizontal = 13.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StateDot(if (hasActiveRules) scheme.primary else scheme.outline, size = 8.dp)
        Text(text, style = MaterialTheme.typography.labelLarge, color = contentColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PriorityTooltipButton(m: DesktopModel) {
    val label = m.strings.get(R.string.routing_priority_button)
    val tooltipText = m.strings.get(R.string.routing_priority_tooltip)
    TooltipArea(
        tooltip = {
            Surface(shape = RowShape, color = MaterialTheme.colorScheme.inverseSurface, shadowElevation = 6.dp) {
                Text(
                    tooltipText,
                    Modifier.widthIn(max = 360.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                )
            }
        },
        delayMillis = 200,
        tooltipPlacement = TooltipPlacement.ComponentRect(
            anchor = Alignment.BottomEnd,
            alignment = Alignment.BottomStart,
            offset = DpOffset(0.dp, 8.dp),
        ),
    ) {
        Box(
            Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.AutoMirrored.Outlined.HelpOutline, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ModeSegmentedControl(
    m: DesktopModel,
    mode: SplitMode,
    exceptCount: Int,
    onlyCount: Int,
    compact: Boolean,
    onSelect: (SplitMode) -> Unit,
) {
    val light = isLightTheme()
    val trackShape = RoundedCornerShape(20.dp)
    val segmentShape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(if (compact) 58.dp else 64.dp)
            .clip(trackShape)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (light) 0.055f else 0.07f))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ModeSegment(
            modifier = Modifier.weight(1f).fillMaxHeight().testTag("routing-mode-except"),
            shape = segmentShape,
            icon = Icons.Rounded.Shield,
            title = m.strings.get(R.string.routing_mode_except_title),
            subtitle = m.strings.get(R.string.routing_mode_except_hint),
            savedCount = exceptCount,
            countTag = "routing-mode-except-count",
            selected = mode == SplitMode.ExceptSelected,
            compact = compact,
            onClick = { onSelect(SplitMode.ExceptSelected) },
        )
        ModeSegment(
            modifier = Modifier.weight(1f).fillMaxHeight().testTag("routing-mode-only"),
            shape = segmentShape,
            icon = Icons.Rounded.FilterAlt,
            title = m.strings.get(R.string.routing_mode_only_title),
            subtitle = m.strings.get(R.string.routing_mode_only_hint),
            savedCount = onlyCount,
            countTag = "routing-mode-only-count",
            selected = mode == SplitMode.OnlySelected,
            compact = compact,
            onClick = { onSelect(SplitMode.OnlySelected) },
        )
    }
}

@Composable
private fun ModeSegment(
    modifier: Modifier,
    shape: RoundedCornerShape,
    icon: ImageVector,
    title: String,
    subtitle: String,
    savedCount: Int,
    countTag: String,
    selected: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val scheme = MaterialTheme.colorScheme
    val container by animateColorAsState(
        when {
            selected -> scheme.primary
            hovered -> scheme.onSurface.copy(alpha = 0.06f)
            else -> Color.Transparent
        },
        colorTween(),
        label = "mode-segment-bg",
    )
    val content by animateColorAsState(
        if (selected) scheme.onPrimary else scheme.onSurface,
        colorTween(),
        label = "mode-segment-fg",
    )
    val subColor by animateColorAsState(
        if (selected) scheme.onPrimary.copy(alpha = 0.82f) else scheme.onSurfaceVariant,
        colorTween(),
        label = "mode-segment-sub",
    )
    Row(
        modifier
            .semantics { this.selected = selected }
            .pressMorph(interaction)
            .clip(shape)
            .background(container)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = if (compact) 10.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
    ) {
        Box(
            Modifier
                .size(if (compact) 30.dp else 34.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(if (selected) scheme.onPrimary.copy(alpha = 0.16f) else scheme.onSurface.copy(alpha = 0.07f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(if (compact) 18.dp else 20.dp), tint = content)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = content, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = subColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!compact && savedCount > 0) {
            Text(
                savedCount.toString(),
                Modifier
                    .testTag(countTag)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (selected) scheme.onPrimary.copy(alpha = 0.18f) else scheme.onSurface.copy(alpha = 0.08f))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
                style = MonoStyle.copy(fontSize = 11.sp),
                color = if (selected) scheme.onPrimary else scheme.onSurfaceVariant,
            )
        }
        if (selected && !compact) {
            Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = content)
        }
    }
}

/* ── Compact Automatic Bypass & Traffic Filters Bar (LAN + Russia/GeoDB + v1.1.0 filters) ─── */

@Composable
private fun AutoBypassBar(
    m: DesktopModel,
    current: DesktopSettings,
    settings: AppSettings,
    status: ServiceStatus,
) {
    GlassPanel(
        Modifier.fillMaxWidth(),
        shape = TileShape,
        padding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
        spacing = 8.dp,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val sideBySide = maxWidth >= 740.dp
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (sideBySide) 8.dp else 10.dp)) {
                if (sideBySide) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        LanBypassRow(m, settings, Modifier.weight(0.95f))
                        Box(Modifier.width(1.dp).height(38.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f)))
                        RussiaBypassRow(m, current, status, Modifier.weight(1.25f))
                    }
                } else {
                    LanBypassRow(m, settings, Modifier.fillMaxWidth())
                    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
                    RussiaBypassRow(m, current, status, Modifier.fillMaxWidth())
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
                if (sideBySide) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        RoutingFilterSwitchRow(
                            label = m.strings.get(R.string.settings_provider_routing),
                            subtitle = m.strings.get(R.string.settings_provider_routing_subtitle),
                            icon = Icons.AutoMirrored.Rounded.AltRoute,
                            checked = settings.providerRouting,
                            switchTag = "routing-provider-switch",
                            compactRow = true,
                            modifier = Modifier.weight(1.26f),
                            onToggle = { enabled -> m.changeSettings({ it.copy(providerRouting = enabled) }, true) },
                        )
                        Box(Modifier.width(1.dp).height(24.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f)))
                        RoutingFilterSwitchRow(
                            label = m.strings.get(R.string.settings_block_quic),
                            subtitle = m.strings.get(R.string.settings_block_quic_subtitle),
                            icon = Icons.Rounded.Bolt,
                            checked = settings.blockQuic,
                            switchTag = "routing-quic-switch",
                            compactRow = true,
                            modifier = Modifier.weight(0.88f),
                            onToggle = { enabled -> m.changeSettings({ it.copy(blockQuic = enabled) }, true) },
                        )
                        Box(Modifier.width(1.dp).height(24.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f)))
                        RoutingFilterSwitchRow(
                            label = m.strings.get(R.string.settings_block_ads),
                            subtitle = m.strings.get(R.string.settings_block_ads_subtitle),
                            icon = Icons.Rounded.Block,
                            checked = settings.blockAds,
                            switchTag = "routing-ads-switch",
                            compactRow = true,
                            modifier = Modifier.weight(0.96f),
                            onToggle = { enabled -> m.changeSettings({ it.copy(blockAds = enabled) }, true) },
                        )
                    }
                } else {
                    RoutingFilterSwitchRow(
                        label = m.strings.get(R.string.settings_provider_routing),
                        subtitle = m.strings.get(R.string.settings_provider_routing_subtitle),
                        icon = Icons.AutoMirrored.Rounded.AltRoute,
                        checked = settings.providerRouting,
                        switchTag = "routing-provider-switch",
                        compactRow = false,
                        modifier = Modifier.fillMaxWidth(),
                        onToggle = { enabled -> m.changeSettings({ it.copy(providerRouting = enabled) }, true) },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
                    RoutingFilterSwitchRow(
                        label = m.strings.get(R.string.settings_block_quic),
                        subtitle = m.strings.get(R.string.settings_block_quic_subtitle),
                        icon = Icons.Rounded.Bolt,
                        checked = settings.blockQuic,
                        switchTag = "routing-quic-switch",
                        compactRow = false,
                        modifier = Modifier.fillMaxWidth(),
                        onToggle = { enabled -> m.changeSettings({ it.copy(blockQuic = enabled) }, true) },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
                    RoutingFilterSwitchRow(
                        label = m.strings.get(R.string.settings_block_ads),
                        subtitle = m.strings.get(R.string.settings_block_ads_subtitle),
                        icon = Icons.Rounded.Block,
                        checked = settings.blockAds,
                        switchTag = "routing-ads-switch",
                        compactRow = false,
                        modifier = Modifier.fillMaxWidth(),
                        onToggle = { enabled -> m.changeSettings({ it.copy(blockAds = enabled) }, true) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoutingFilterSwitchRow(
    label: String,
    subtitle: String,
    icon: ImageVector,
    checked: Boolean,
    switchTag: String,
    compactRow: Boolean,
    modifier: Modifier = Modifier,
    onToggle: (Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val scheme = MaterialTheme.colorScheme
    TooltipArea(
        tooltip = {
            Surface(shape = RowShape, color = scheme.inverseSurface, shadowElevation = 6.dp) {
                Text(
                    subtitle,
                    Modifier.widthIn(max = 320.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.inverseOnSurface,
                )
            }
        },
        modifier = modifier,
        delayMillis = 280,
        tooltipPlacement = TooltipPlacement.ComponentRect(Alignment.BottomStart, Alignment.BottomStart, DpOffset(0.dp, 8.dp)),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(interaction, indication = null) { onToggle(!checked) },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compactRow) 10.dp else 12.dp),
        ) {
            if (compactRow) {
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (checked) scheme.primaryContainer else scheme.onSurface.copy(alpha = 0.07f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        icon,
                        null,
                        Modifier.size(15.dp),
                        tint = if (checked) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
                    )
                }
                Text(
                    label,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                PresetIconBadge(icon, active = checked)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Switch(
                checked = checked,
                onCheckedChange = onToggle,
                modifier = Modifier.testTag(switchTag),
                interactionSource = interaction,
            )
        }
    }
}

@Composable
private fun LanBypassRow(m: DesktopModel, settings: AppSettings, modifier: Modifier) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier.clickable(interaction, indication = null) { m.changeSettings({ s -> s.copy(bypassLan = !s.bypassLan) }) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PresetIconBadge(Icons.Rounded.Lan, active = settings.bypassLan)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(m.strings.get(R.string.routing_lan_title), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                m.strings.get(R.string.routing_lan_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = settings.bypassLan,
            onCheckedChange = { m.changeSettings({ s -> s.copy(bypassLan = it) }) },
            modifier = Modifier.testTag("routing-lan-switch"),
            interactionSource = interaction,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RussiaBypassRow(
    m: DesktopModel,
    current: DesktopSettings,
    status: ServiceStatus,
    modifier: Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val geoFailed = !status.geoError.isNullOrBlank() && !status.geoUpdating
    val hintText = when {
        geoFailed -> m.strings.get(R.string.routing_geo_failed, status.geoError.orEmpty())
        current.splitMode == SplitMode.OnlySelected -> m.strings.get(R.string.routing_russia_hint_only)
        else -> m.strings.get(R.string.routing_russia_hint)
    }
    val actionLabel = m.strings.get(
        if (status.geoReady) R.string.routing_geo_update_action else R.string.routing_geo_download_action,
    )

    Row(
        modifier.clickable(interaction, indication = null) { m.changeDesktop({ it.copy(bypassRussia = !it.bypassRussia) }) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PresetIconBadge(Icons.Rounded.Public, active = current.bypassRussia)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    m.strings.get(R.string.routing_russia_title),
                    Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                GeoStatusBadge(m, status)
            }
            Text(
                hintText,
                style = MaterialTheme.typography.bodySmall,
                color = if (geoFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (geoFailed) 2 else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TooltipArea(
            tooltip = {
                Surface(shape = PillShape, color = MaterialTheme.colorScheme.inverseSurface, shadowElevation = 6.dp) {
                    Text(
                        actionLabel,
                        Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                    )
                }
            },
            delayMillis = 300,
            tooltipPlacement = TooltipPlacement.ComponentRect(Alignment.TopCenter, Alignment.BottomCenter, DpOffset(0.dp, (-8).dp)),
        ) {
            PanelIconButton(
                icon = if (status.geoReady) Icons.Rounded.Refresh else Icons.Rounded.Download,
                contentDescription = actionLabel,
                modifier = Modifier.testTag("routing-geo-refresh"),
                size = 36.dp,
                checked = !status.geoReady && !status.geoUpdating && status.state != "unavailable",
                enabled = !status.geoUpdating && status.state != "unavailable",
            ) { m.updateGeo() }
        }
        Switch(
            checked = current.bypassRussia,
            onCheckedChange = { m.changeDesktop({ d -> d.copy(bypassRussia = it) }) },
            modifier = Modifier.testTag("routing-russia-switch"),
            interactionSource = interaction,
        )
    }
}

@Composable
private fun PresetIconBadge(icon: ImageVector, active: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val container by animateColorAsState(
        if (active) scheme.primaryContainer else scheme.onSurface.copy(alpha = 0.07f),
        colorTween(),
        label = "preset-badge-bg",
    )
    val tint by animateColorAsState(
        if (active) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
        colorTween(),
        label = "preset-badge-fg",
    )
    Box(
        Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(container),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(19.dp), tint = tint)
    }
}

@Composable
private fun GeoStatusBadge(m: DesktopModel, status: ServiceStatus) {
    val semantic = LocalSemanticColors.current
    val scheme = MaterialTheme.colorScheme
    val geoFailed = !status.geoError.isNullOrBlank() && !status.geoUpdating
    val label = when {
        status.state == "unavailable" -> m.strings.get(R.string.routing_geo_unavailable)
        status.geoUpdating -> m.strings.get(R.string.routing_geo_updating)
        status.geoReady -> m.strings.get(
            R.string.routing_geo_ready,
            m.strings.bytes(status.geoBytes).toString(),
            m.strings.relativeTime(status.geoUpdatedAt),
        )
        else -> m.strings.get(R.string.routing_geo_missing)
    }
    Row(
        Modifier
            .testTag("routing-geo-status")
            .clip(RoundedCornerShape(10.dp))
            .background(if (geoFailed) scheme.errorContainer.copy(alpha = 0.65f) else scheme.onSurface.copy(alpha = 0.07f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        when {
            status.geoUpdating -> LoadingIndicator(Modifier.size(13.dp), color = scheme.primary)
            geoFailed -> StateDot(scheme.error, 6.dp)
            status.geoReady -> StateDot(semantic.connected, 6.dp)
            else -> StateDot(scheme.outline, 6.dp)
        }
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (geoFailed) scheme.onErrorContainer else scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/* ── Applications Rules Panel ─────────────────────────────────────────────────────────────── */

@Composable
private fun AppsRulePanel(
    m: DesktopModel,
    current: DesktopSettings,
    known: List<DesktopApp>,
    useLazy: Boolean,
    modifier: Modifier,
    onOpenPicker: () -> Unit,
) {
    var query by remember(current.splitMode) { mutableStateOf("") }
    val appsAlpha by animateFloatAsState(if (current.applicationsEnabled) 1f else 0.55f, colorTween(), label = "routing-apps-alpha")
    val knownByProcess = remember(known) { known.associateBy { it.process.lowercase() } }

    val visibleApps = remember(current.applications, knownByProcess, query) {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) current.applications
        else current.applications.filter { process ->
            val app = knownByProcess[process.lowercase()]
            needle in process.lowercase() || (app != null && needle in app.name.lowercase())
        }
    }
    val quickAddProcess = remember(query, current.applications) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) null
        else runCatching { RuleValidation.application(trimmed) }.getOrNull()
            ?.takeIf { candidate -> current.applications.none { it.equals(candidate, ignoreCase = true) } }
    }

    fun addQuickProcess(process: String) {
        m.changeDesktop({ d ->
            if (d.applications.any { it.equals(process, ignoreCase = true) }) d
            else d.updateActiveRules { r -> r.copy(applications = r.applications + process) }
        })
        query = ""
    }

    GlassPanel(modifier, padding = PaddingValues(18.dp), spacing = 12.dp) {
        RuleSectionHeader(
            title = m.strings.get(R.string.routing_apps_title),
            directionBadge = directionLabel(m, current.splitMode, current.applicationsEnabled),
            count = current.applications.size,
            enabled = current.applicationsEnabled,
            switchTag = "routing-apps-switch",
            onToggleEnabled = { enabled -> m.changeDesktop({ d -> d.updateActiveRules { r -> r.copy(applicationsEnabled = enabled) } }) },
            extraActions = {
                CompactTonalAction(
                    text = m.strings.get(R.string.routing_apps_choose),
                    icon = Icons.Rounded.Add,
                    modifier = Modifier.testTag("routing-apps-choose"),
                    onClick = onOpenPicker,
                )
            },
        )

        AnimatedVisibility(
            visible = !current.applicationsEnabled,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            PausedBanner(m.strings.get(R.string.routing_apps_paused_banner))
        }

        // Instant filter + quick process add bar
        Box(
            Modifier.onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Enter && quickAddProcess != null) {
                    addQuickProcess(quickAddProcess)
                    true
                } else false
            },
        ) {
            GlassField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().testTag("routing-apps-search"),
                placeholder = m.strings.get(R.string.routing_apps_search_placeholder),
                leading = Icons.Rounded.Search,
                singleLineHeight = 40.dp,
                textStyle = MaterialTheme.typography.bodyMedium,
                trailing = if (query.isNotEmpty()) {
                    {
                        PanelIconButton(
                            Icons.Rounded.Close,
                            m.strings.get(R.string.action_clear),
                            size = 28.dp,
                        ) { query = "" }
                    }
                } else null,
            )
        }

        if (quickAddProcess != null) {
            QuickAddRow(
                text = m.strings.get(R.string.routing_apps_quick_add, quickAddProcess),
                modifier = Modifier.testTag("routing-apps-quick-add"),
                onClick = { addQuickProcess(quickAddProcess) },
            )
        }

        if (current.applications.isEmpty()) {
            RuleEmptyState(
                icon = Icons.Rounded.Apps,
                title = m.strings.get(R.string.routing_apps_empty_title),
                hint = m.strings.get(
                    if (current.splitMode == SplitMode.ExceptSelected) R.string.routing_apps_empty_except
                    else R.string.routing_apps_empty_only,
                ),
                modifier = if (useLazy) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
                actionText = m.strings.get(R.string.routing_apps_choose),
                onAction = onOpenPicker,
            )
        } else if (visibleApps.isEmpty()) {
            RuleEmptyState(
                icon = Icons.Rounded.SearchOff,
                title = m.strings.get(R.string.routing_apps_no_match, query.trim()),
                hint = null,
                modifier = if (useLazy) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
            )
        } else if (useLazy) {
            val listState = rememberLazyListState()
            LaunchedEffect(current.splitMode) {
                if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
                    listState.scrollToItem(0)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(end = 10.dp).testTag("routing-apps-list"),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(visibleApps, key = { it.lowercase() }) { process ->
                        AppRuleRow(
                            m = m,
                            process = process,
                            app = knownByProcess[process.lowercase()],
                            alpha = appsAlpha,
                            onRemove = {
                                m.changeDesktop({ d ->
                                    d.updateActiveRules { r -> r.copy(applications = r.applications.filterNot { it.equals(process, ignoreCase = true) }) }
                                })
                            },
                        )
                    }
                }
                VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxWidth().testTag("routing-apps-list"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                visibleApps.forEach { process ->
                    key(process.lowercase()) {
                        AppRuleRow(
                            m = m,
                            process = process,
                            app = knownByProcess[process.lowercase()],
                            alpha = appsAlpha,
                            onRemove = {
                                m.changeDesktop({ d ->
                                    d.updateActiveRules { r -> r.copy(applications = r.applications.filterNot { it.equals(process, ignoreCase = true) }) }
                                })
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppRuleRow(
    m: DesktopModel,
    process: String,
    app: DesktopApp?,
    alpha: Float,
    onRemove: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val scheme = MaterialTheme.colorScheme
    val keyTag = process.lowercase()
    val rowBg by animateColorAsState(
        scheme.onSurface.copy(alpha = if (hovered) 0.085f else 0.045f),
        colorTween(),
        label = "app-row-bg",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .testTag("routing-app-$keyTag")
            .graphicsLayer { this.alpha = alpha }
            .clip(RoundedCornerShape(18.dp))
            .background(rowBg)
            .hoverable(interaction)
            .padding(start = 10.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(
            icon = rememberAppIcon(app?.path),
            fallback = Icons.Rounded.Terminal,
            modifier = Modifier.testTag("routing-app-icon-$keyTag"),
            size = 36.dp,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                app?.name ?: AppCatalog.prettify(process),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                process,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (app?.running == true) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(scheme.primaryContainer.copy(alpha = if (isLightTheme()) 0.7f else 0.5f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                StateDot(LocalSemanticColors.current.latencyFast, 6.dp)
                Text(
                    m.strings.get(R.string.routing_apps_running_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onPrimaryContainer,
                    maxLines = 1,
                )
            }
        }
        PanelIconButton(
            icon = Icons.Rounded.Close,
            contentDescription = m.strings.get(R.string.routing_apps_remove),
            modifier = Modifier.testTag("routing-app-remove-$keyTag"),
            size = 34.dp,
            onClick = onRemove,
        )
    }
}

/* ── Unified Sites & Custom Rules Panel ───────────────────────────────────────────────────── */

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SitesAndRulesPanel(
    m: DesktopModel,
    current: DesktopSettings,
    settings: AppSettings,
    activeTab: SitesPanelTab,
    onSelectTab: (SitesPanelTab) -> Unit,
    useLazy: Boolean,
    modifier: Modifier,
    onOpenBulk: () -> Unit,
) {
    var input by remember(current.splitMode) { mutableStateOf("") }
    var inputError by remember(current.splitMode) { mutableStateOf<String?>(null) }
    var filter by remember(current.splitMode) { mutableStateOf(SiteFilter.All) }
    var searchOpen by remember(current.splitMode) { mutableStateOf(false) }
    var searchQuery by remember(current.splitMode) { mutableStateOf("") }
    var editingKey by remember(current.splitMode) { mutableStateOf<String?>(null) }
    var editDraft by remember(current.splitMode) { mutableStateOf("") }
    var editError by remember(current.splitMode) { mutableStateOf<String?>(null) }

    val sitesAlpha by animateFloatAsState(if (current.sitesEnabled) 1f else 0.55f, colorTween(), label = "routing-sites-alpha")
    val allRules = remember(current.domains, current.networks) {
        current.domains.map { SiteRule.Domain(it) } + current.networks.map { SiteRule.Network(it) }
    }
    val visibleRules = remember(allRules, filter, searchQuery) {
        val byKind = when (filter) {
            SiteFilter.All -> allRules
            SiteFilter.Domains -> allRules.filterIsInstance<SiteRule.Domain>()
            SiteFilter.Networks -> allRules.filterIsInstance<SiteRule.Network>()
        }
        val needle = searchQuery.trim().lowercase()
        if (needle.isEmpty()) byKind else byKind.filter { needle in it.value.lowercase() }
    }

    // Reset filter to All if the active subset becomes empty while rules exist elsewhere.
    LaunchedEffect(current.domains.size, current.networks.size, filter) {
        if (filter == SiteFilter.Domains && current.domains.isEmpty() && current.networks.isNotEmpty()) filter = SiteFilter.All
        if (filter == SiteFilter.Networks && current.networks.isEmpty() && current.domains.isNotEmpty()) filter = SiteFilter.All
    }

    fun submitQuickAdd() {
        val rawInput = input
        if (rawInput.isBlank()) return
        val result = RoutingRuleParser.parseBatch(rawInput, current.domains, current.networks)
        if (result.addedCount > 0) {
            m.changeDesktop({ d ->
                val fresh = RoutingRuleParser.parseBatch(rawInput, d.domains, d.networks)
                if (fresh.addedCount > 0) {
                    d.updateActiveRules { r -> r.copy(domains = fresh.nextDomains, networks = fresh.nextNetworks) }
                } else d
            })
        }
        when {
            result.invalidTokens.isNotEmpty() && result.addedCount > 0 -> {
                input = result.invalidTokens.joinToString(", ")
                inputError = m.strings.get(
                    R.string.routing_sites_invalid_partial,
                    result.addedCount,
                    result.invalidTokens.take(3).joinToString(", "),
                )
            }
            result.invalidTokens.isNotEmpty() -> {
                inputError = m.strings.get(R.string.routing_sites_error_invalid, result.invalidTokens.first())
            }
            result.addedCount == 0 && result.duplicates.isNotEmpty() -> {
                inputError = m.strings.get(R.string.routing_sites_error_duplicate, result.duplicates.first())
            }
            else -> {
                input = ""
                inputError = null
            }
        }
    }

    fun commitEdit(rule: SiteRule) {
        val rawDraft = editDraft
        when (val result = RoutingRuleParser.replace(rule, rawDraft, current.domains, current.networks)) {
            is SiteEditResult.Success -> {
                m.changeDesktop({ d ->
                    when (val fresh = RoutingRuleParser.replace(rule, rawDraft, d.domains, d.networks)) {
                        is SiteEditResult.Success -> {
                            d.updateActiveRules { r -> r.copy(domains = fresh.nextDomains, networks = fresh.nextNetworks) }
                        }
                        else -> d
                    }
                })
                editingKey = null
                editDraft = ""
                editError = null
            }
            SiteEditResult.Unchanged -> {
                editingKey = null
                editDraft = ""
                editError = null
            }
            is SiteEditResult.Duplicate -> {
                editError = m.strings.get(R.string.routing_sites_error_duplicate, result.value)
            }
            is SiteEditResult.Invalid -> {
                editError = m.strings.get(R.string.routing_sites_error_invalid, result.token.ifEmpty { rule.value })
            }
        }
    }

    fun removeRule(rule: SiteRule) {
        if (editingKey == rule.key) {
            editingKey = null
            editError = null
        }
        m.changeDesktop({ d ->
            when (rule) {
                is SiteRule.Domain -> d.updateActiveRules { r -> r.copy(domains = r.domains.filterNot { it.equals(rule.value, ignoreCase = true) }) }
                is SiteRule.Network -> d.updateActiveRules { r -> r.copy(networks = r.networks.filterNot { it.equals(rule.value, ignoreCase = true) }) }
            }
        })
    }

    GlassPanel(modifier, padding = PaddingValues(18.dp), spacing = 11.dp) {
        RuleSectionHeader(
            title = m.strings.get(R.string.routing_sites_panel_title),
            directionBadge = if (activeTab == SitesPanelTab.ModeSites) {
                directionLabel(m, current.splitMode, current.sitesEnabled)
            } else {
                m.strings.get(R.string.routing_tab_custom_rules)
            },
            count = if (activeTab == SitesPanelTab.ModeSites) allRules.size else settings.customRules.size,
            enabled = if (activeTab == SitesPanelTab.ModeSites) current.sitesEnabled else true,
            switchTag = "routing-sites-switch",
            showSwitch = activeTab == SitesPanelTab.ModeSites,
            onToggleEnabled = { enabled -> m.changeDesktop({ d -> d.updateActiveRules { r -> r.copy(sitesEnabled = enabled) } }) },
            extraActions = {
                if (activeTab == SitesPanelTab.ModeSites) {
                    TooltipArea(
                        tooltip = {
                            Surface(shape = PillShape, color = MaterialTheme.colorScheme.inverseSurface, shadowElevation = 6.dp) {
                                Text(
                                    m.strings.get(R.string.routing_sites_bulk_action),
                                    Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.inverseOnSurface,
                                )
                            }
                        },
                        delayMillis = 300,
                        tooltipPlacement = TooltipPlacement.ComponentRect(Alignment.TopCenter, Alignment.BottomCenter, DpOffset(0.dp, (-8).dp)),
                    ) {
                        PanelIconButton(
                            icon = Icons.Rounded.EditNote,
                            contentDescription = m.strings.get(R.string.routing_sites_bulk_action),
                            modifier = Modifier.testTag("routing-sites-bulk"),
                            size = 38.dp,
                            onClick = onOpenBulk,
                        )
                    }
                }
            },
        )

        SitesTabSegmentedRow(
            m = m,
            activeTab = activeTab,
            modeSitesCount = allRules.size,
            modeSitesEnabled = current.sitesEnabled,
            customRulesCount = settings.customRules.size,
            onSelectTab = onSelectTab,
        )

        if (activeTab == SitesPanelTab.CustomRules) {
            CustomRulesContent(
                m = m,
                settings = settings,
                useLazy = useLazy,
                modifier = if (useLazy) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
            )
        } else {
            AnimatedVisibility(
                visible = !current.sitesEnabled,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                PausedBanner(m.strings.get(R.string.routing_sites_paused_banner))
            }

            // Unified quick-add bar: auto-detects domains, IPs, CIDRs, and multi-entry paste
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown && event.key == Key.Enter) {
                                    submitQuickAdd()
                                    true
                                } else false
                            },
                    ) {
                        GlassField(
                            value = input,
                            onValueChange = { input = it; inputError = null },
                            modifier = Modifier.fillMaxWidth().testTag("routing-site-input"),
                            placeholder = m.strings.get(R.string.routing_sites_input_placeholder),
                            leading = Icons.Rounded.Language,
                            isError = inputError != null,
                            singleLineHeight = 40.dp,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            trailing = if (input.isNotEmpty()) {
                                {
                                    PanelIconButton(
                                        Icons.Rounded.Close,
                                        m.strings.get(R.string.action_clear),
                                        size = 28.dp,
                                    ) { input = ""; inputError = null }
                                }
                            } else null,
                        )
                    }
                    val canAdd = input.isNotBlank()
                    val addInteraction = remember { MutableInteractionSource() }
                    Box(
                        Modifier
                            .size(40.dp)
                            .testTag("routing-site-add")
                            .pressMorph(addInteraction, canAdd)
                            .clip(CircleShape)
                            .background(
                                if (canAdd) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                            )
                            .clickable(addInteraction, indication = null, enabled = canAdd, role = Role.Button, onClick = ::submitQuickAdd),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.Add,
                            m.strings.get(R.string.action_add),
                            Modifier.size(20.dp),
                            tint = if (canAdd) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        )
                    }
                }
                if (inputError != null) {
                    Text(
                        inputError!!,
                        Modifier.padding(start = 12.dp).testTag("routing-site-error"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Compact type filter pills + search toggle for larger lists
            if (allRules.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SmallFilterChip(
                        label = "${m.strings.get(R.string.routing_sites_filter_all)} · ${allRules.size}",
                        selected = filter == SiteFilter.All,
                        modifier = Modifier.testTag("routing-sites-filter-all"),
                    ) { filter = SiteFilter.All }
                    if (current.domains.isNotEmpty()) {
                        SmallFilterChip(
                            label = "${m.strings.get(R.string.routing_sites_filter_domains)} · ${current.domains.size}",
                            selected = filter == SiteFilter.Domains,
                            modifier = Modifier.testTag("routing-sites-filter-domains"),
                        ) { filter = SiteFilter.Domains }
                    }
                    if (current.networks.isNotEmpty()) {
                        SmallFilterChip(
                            label = "${m.strings.get(R.string.routing_sites_filter_networks)} · ${current.networks.size}",
                            selected = filter == SiteFilter.Networks,
                            modifier = Modifier.testTag("routing-sites-filter-networks"),
                        ) { filter = SiteFilter.Networks }
                    }
                    Spacer(Modifier.weight(1f))
                    if (allRules.size >= 4 || searchOpen) {
                        PanelIconButton(
                            icon = if (searchOpen) Icons.Rounded.Close else Icons.Rounded.Search,
                            contentDescription = m.strings.get(R.string.routing_sites_search_placeholder),
                            modifier = Modifier.testTag("routing-sites-search-toggle"),
                            size = 30.dp,
                            checked = searchOpen,
                        ) {
                            searchOpen = !searchOpen
                            if (!searchOpen) searchQuery = ""
                        }
                    }
                }
                AnimatedVisibility(visible = searchOpen) {
                    GlassField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.fillMaxWidth().testTag("routing-sites-search"),
                        placeholder = m.strings.get(R.string.routing_sites_search_placeholder),
                        leading = Icons.Rounded.Search,
                        singleLineHeight = 36.dp,
                        textStyle = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            if (allRules.isEmpty()) {
                RuleEmptyState(
                    icon = Icons.Rounded.Language,
                    title = m.strings.get(R.string.routing_sites_empty_title),
                    hint = m.strings.get(R.string.routing_sites_empty_hint),
                    modifier = if (useLazy) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
                )
            } else if (visibleRules.isEmpty()) {
                RuleEmptyState(
                    icon = Icons.Rounded.SearchOff,
                    title = m.strings.get(R.string.routing_sites_no_match, searchQuery.trim()),
                    hint = null,
                    modifier = if (useLazy) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
                )
            } else if (useLazy) {
                val listState = rememberLazyListState()
                LaunchedEffect(current.splitMode) {
                    if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
                        listState.scrollToItem(0)
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().padding(end = 10.dp).testTag("routing-sites-list"),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(visibleRules, key = { it.key }) { rule ->
                            SiteRuleRow(
                                m = m,
                                rule = rule,
                                alpha = sitesAlpha,
                                editing = editingKey == rule.key,
                                editDraft = if (editingKey == rule.key) editDraft else "",
                                editError = if (editingKey == rule.key) editError else null,
                                onStartEdit = {
                                    editingKey = rule.key
                                    editDraft = rule.value
                                    editError = null
                                },
                                onDraftChange = { editDraft = it; editError = null },
                                onCommitEdit = { commitEdit(rule) },
                                onCancelEdit = { editingKey = null; editError = null },
                                onRemove = { removeRule(rule) },
                            )
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
            } else {
                Column(Modifier.fillMaxWidth().testTag("routing-sites-list"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    visibleRules.forEach { rule ->
                        key(rule.key) {
                            SiteRuleRow(
                                m = m,
                                rule = rule,
                                alpha = sitesAlpha,
                                editing = editingKey == rule.key,
                                editDraft = if (editingKey == rule.key) editDraft else "",
                                editError = if (editingKey == rule.key) editError else null,
                                onStartEdit = {
                                    editingKey = rule.key
                                    editDraft = rule.value
                                    editError = null
                                },
                                onDraftChange = { editDraft = it; editError = null },
                                onCommitEdit = { commitEdit(rule) },
                                onCancelEdit = { editingKey = null; editError = null },
                                onRemove = { removeRule(rule) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SitesTabSegmentedRow(
    m: DesktopModel,
    activeTab: SitesPanelTab,
    modeSitesCount: Int,
    modeSitesEnabled: Boolean,
    customRulesCount: Int,
    onSelectTab: (SitesPanelTab) -> Unit,
) {
    val light = isLightTheme()
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .height(38.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(scheme.onSurface.copy(alpha = if (light) 0.05f else 0.065f))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SitesTabPill(
            label = m.strings.get(R.string.routing_tab_mode_sites),
            count = modeSitesCount,
            countMuted = !modeSitesEnabled,
            selected = activeTab == SitesPanelTab.ModeSites,
            modifier = Modifier.weight(1f).fillMaxHeight().testTag("routing-tab-mode-sites"),
            onClick = { onSelectTab(SitesPanelTab.ModeSites) },
        )
        SitesTabPill(
            label = m.strings.get(R.string.routing_tab_custom_rules),
            count = customRulesCount,
            countMuted = false,
            selected = activeTab == SitesPanelTab.CustomRules,
            modifier = Modifier.weight(1f).fillMaxHeight().testTag("routing-tab-custom-rules"),
            onClick = { onSelectTab(SitesPanelTab.CustomRules) },
        )
    }
}

@Composable
private fun SitesTabPill(
    label: String,
    count: Int,
    countMuted: Boolean,
    selected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val scheme = MaterialTheme.colorScheme
    val container by animateColorAsState(
        when {
            selected -> scheme.primaryContainer
            hovered -> scheme.onSurface.copy(alpha = 0.06f)
            else -> Color.Transparent
        },
        colorTween(),
        label = "sites-tab-bg",
    )
    val content by animateColorAsState(
        if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
        colorTween(),
        label = "sites-tab-fg",
    )
    Row(
        modifier
            .semantics { this.selected = selected }
            .pressMorph(interaction)
            .clip(RoundedCornerShape(13.dp))
            .background(container)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (count > 0) {
            Text(
                count.toString(),
                Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(
                        when {
                            selected -> scheme.primary.copy(alpha = if (countMuted) 0.12f else 0.22f)
                            else -> scheme.onSurface.copy(alpha = 0.08f)
                        },
                    )
                    .padding(horizontal = 6.dp, vertical = 1.dp),
                style = MonoStyle.copy(fontSize = 11.sp),
                color = if (selected && !countMuted) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
            )
        }
    }
}

/* ── Custom Rules Tab Content (v1.1.0 Priority Overrides) ─────────────────────────────────── */

@Composable
private fun CustomRulesContent(
    m: DesktopModel,
    settings: AppSettings,
    useLazy: Boolean,
    modifier: Modifier,
) {
    val s = m.strings
    var selectedAction by remember { mutableStateOf(CustomRules.Action.Proxy) }
    var draft by remember { mutableStateOf("") }
    var rejected by remember { mutableStateOf(false) }
    var editingEntry by remember(selectedAction) { mutableStateOf<String?>(null) }
    var editDraft by remember(selectedAction) { mutableStateOf("") }
    var editError by remember(selectedAction) { mutableStateOf(false) }

    val entries = settings.customRules.of(selectedAction)

    fun submitRule() {
        if (draft.isBlank()) {
            rejected = false
            return
        }
        if (m.addCustomRule(selectedAction, draft)) {
            draft = ""
            rejected = false
        } else {
            rejected = true
        }
    }

    fun commitEdit(oldEntry: String) {
        val normalized = CustomRules.normalize(editDraft)
        if (normalized == null) {
            editError = true
            return
        }
        if (normalized != oldEntry) {
            m.changeSettings({
                it.copy(customRules = it.customRules.removing(selectedAction, oldEntry).adding(selectedAction, normalized))
            })
        }
        editingEntry = null
        editDraft = ""
        editError = false
    }

    Column(
        modifier.testTag("custom-rules-panel"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            s.get(R.string.routing_custom_hint_short),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CustomRules.Action.entries.forEach { action ->
                CustomRuleActionChip(
                    m = m,
                    action = action,
                    count = settings.customRules.of(action).size,
                    selected = selectedAction == action,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        selectedAction = action
                        rejected = false
                    },
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .weight(1f)
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.Enter) {
                                submitRule()
                                true
                            } else false
                        },
                ) {
                    GlassField(
                        value = draft,
                        onValueChange = { draft = it; rejected = false },
                        modifier = Modifier.fillMaxWidth().testTag("custom-rule-input"),
                        placeholder = s.get(R.string.custom_rules_input_hint),
                        leading = Icons.AutoMirrored.Rounded.Rule,
                        isError = rejected,
                        singleLineHeight = 40.dp,
                        textStyle = MaterialTheme.typography.bodyMedium,
                        trailing = if (draft.isNotEmpty()) {
                            {
                                PanelIconButton(
                                    Icons.Rounded.Close,
                                    s.get(R.string.action_clear),
                                    size = 28.dp,
                                ) { draft = ""; rejected = false }
                            }
                        } else null,
                    )
                }
                val canAdd = draft.isNotBlank()
                val addInteraction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .size(40.dp)
                        .testTag("custom-rule-add")
                        .pressMorph(addInteraction, canAdd)
                        .clip(CircleShape)
                        .background(
                            if (canAdd) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                        )
                        .clickable(addInteraction, indication = null, enabled = canAdd, role = Role.Button, onClick = ::submitRule),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Rounded.Add,
                        s.get(R.string.action_add),
                        Modifier.size(20.dp),
                        tint = if (canAdd) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    )
                }
            }
            if (rejected) {
                Text(
                    s.get(R.string.custom_rules_input_error),
                    Modifier.padding(start = 12.dp).testTag("custom-rule-error"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (entries.isEmpty()) {
            RuleEmptyState(
                icon = customActionIcon(selectedAction),
                title = s.get(R.string.custom_rules_empty),
                hint = s.get(R.string.routing_custom_empty_hint),
                modifier = if (useLazy) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
            )
        } else if (useLazy) {
            val listState = rememberLazyListState()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(end = 10.dp).testTag("custom-rules-list"),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(entries, key = { "${selectedAction.name}:$it" }) { entry ->
                        CustomRuleRow(
                            m = m,
                            action = selectedAction,
                            entry = entry,
                            editing = editingEntry == entry,
                            editDraft = if (editingEntry == entry) editDraft else "",
                            editError = if (editingEntry == entry) editError else false,
                            onStartEdit = {
                                editingEntry = entry
                                editDraft = entry.removePrefix("domain:")
                                editError = false
                            },
                            onDraftChange = { editDraft = it; editError = false },
                            onCommitEdit = { commitEdit(entry) },
                            onCancelEdit = { editingEntry = null; editError = false },
                            onRemove = {
                                if (editingEntry == entry) editingEntry = null
                                m.removeCustomRule(selectedAction, entry)
                            },
                        )
                    }
                }
                VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxWidth().testTag("custom-rules-list"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                entries.forEach { entry ->
                    key("${selectedAction.name}:$entry") {
                        CustomRuleRow(
                            m = m,
                            action = selectedAction,
                            entry = entry,
                            editing = editingEntry == entry,
                            editDraft = if (editingEntry == entry) editDraft else "",
                            editError = if (editingEntry == entry) editError else false,
                            onStartEdit = {
                                editingEntry = entry
                                editDraft = entry.removePrefix("domain:")
                                editError = false
                            },
                            onDraftChange = { editDraft = it; editError = false },
                            onCommitEdit = { commitEdit(entry) },
                            onCancelEdit = { editingEntry = null; editError = false },
                            onRemove = {
                                if (editingEntry == entry) editingEntry = null
                                m.removeCustomRule(selectedAction, entry)
                            },
                        )
                    }
                }
            }
        }
    }
}

private fun customActionIcon(action: CustomRules.Action): ImageVector = when (action) {
    CustomRules.Action.Proxy -> Icons.Rounded.Shield
    CustomRules.Action.Direct -> Icons.Rounded.Public
    CustomRules.Action.Block -> Icons.Rounded.Block
}

@Composable
private fun customActionColors(action: CustomRules.Action): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val light = isLightTheme()
    return when (action) {
        CustomRules.Action.Proxy -> scheme.primaryContainer.copy(alpha = if (light) 0.85f else 0.72f) to scheme.onPrimaryContainer
        CustomRules.Action.Direct -> semantic.connected.copy(alpha = if (light) 0.16f else 0.22f) to (if (light) scheme.onSurface else semantic.connected)
        CustomRules.Action.Block -> scheme.errorContainer.copy(alpha = if (light) 0.85f else 0.72f) to scheme.onErrorContainer
    }
}

@Composable
private fun CustomRuleActionChip(
    m: DesktopModel,
    action: CustomRules.Action,
    count: Int,
    selected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val (activeBg, activeFg) = customActionColors(action)
    val bg by animateColorAsState(
        when {
            selected -> activeBg
            hovered -> scheme.onSurface.copy(alpha = 0.09f)
            else -> scheme.onSurface.copy(alpha = 0.055f)
        },
        colorTween(),
        label = "custom-action-bg",
    )
    val fg by animateColorAsState(
        if (selected) activeFg else scheme.onSurfaceVariant,
        colorTween(),
        label = "custom-action-fg",
    )
    val label = when (action) {
        CustomRules.Action.Proxy -> s.get(R.string.custom_rules_action_proxy)
        CustomRules.Action.Direct -> s.get(R.string.custom_rules_action_direct)
        CustomRules.Action.Block -> s.get(R.string.custom_rules_action_block)
    }
    val tag = when (action) {
        CustomRules.Action.Proxy -> "custom-rule-action-proxy"
        CustomRules.Action.Direct -> "custom-rule-action-direct"
        CustomRules.Action.Block -> "custom-rule-action-block"
    }
    Row(
        modifier
            .testTag(tag)
            .semantics { this.selected = selected }
            .pressMorph(interaction)
            .clip(PillShape)
            .background(bg)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        Icon(customActionIcon(action), null, Modifier.size(15.dp), tint = fg)
        Text(
            if (count > 0) "$label · $count" else label,
            style = MaterialTheme.typography.labelMedium,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CustomRuleRow(
    m: DesktopModel,
    action: CustomRules.Action,
    entry: String,
    editing: Boolean,
    editDraft: String,
    editError: Boolean,
    onStartEdit: () -> Unit,
    onDraftChange: (String) -> Unit,
    onCommitEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val s = m.strings
    if (editing) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        Column(
            Modifier
                .fillMaxWidth()
                .testTag("custom-rule-editing-$entry")
                .clip(RoundedCornerShape(18.dp))
                .background(scheme.primaryContainer.copy(alpha = if (isLightTheme()) 0.45f else 0.35f))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    Modifier
                        .weight(1f)
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown) {
                                when (event.key) {
                                    Key.Enter -> { onCommitEdit(); true }
                                    Key.Escape -> { onCancelEdit(); true }
                                    else -> false
                                }
                            } else false
                        },
                ) {
                    GlassField(
                        value = editDraft,
                        onValueChange = onDraftChange,
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("custom-rule-edit-input"),
                        isError = editError,
                        singleLineHeight = 36.dp,
                        textStyle = MaterialTheme.typography.bodyMedium,
                    )
                }
                PanelIconButton(
                    icon = Icons.Rounded.Check,
                    contentDescription = s.get(R.string.routing_sites_save_item),
                    modifier = Modifier.testTag("custom-rule-edit-save"),
                    checked = true,
                    size = 34.dp,
                    onClick = onCommitEdit,
                )
                PanelIconButton(
                    icon = Icons.Rounded.Close,
                    contentDescription = s.get(R.string.action_cancel),
                    modifier = Modifier.testTag("custom-rule-edit-cancel"),
                    size = 34.dp,
                    onClick = onCancelEdit,
                )
            }
            if (editError) {
                Text(
                    s.get(R.string.custom_rules_input_error),
                    Modifier.padding(start = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.error,
                )
            }
        }
        return
    }

    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val rowBg by animateColorAsState(
        scheme.onSurface.copy(alpha = if (hovered) 0.085f else 0.045f),
        colorTween(),
        label = "custom-rule-row-bg",
    )
    val (badgeBg, badgeFg) = customActionColors(action)
    val lower = entry.lowercase()
    val isMono = CustomRules.isAddress(entry) ||
        lower.startsWith("geosite:") ||
        lower.startsWith("geoip:") ||
        lower.startsWith("regexp:")
    val kindLabel = when {
        lower.startsWith("domain:") -> s.get(R.string.custom_rules_prefix_domain)
        lower.startsWith("geosite:") -> "geosite · ${s.get(R.string.routing_custom_kind_geo)}"
        lower.startsWith("geoip:") -> "geoip · ${s.get(R.string.routing_custom_kind_geo)}"
        lower.startsWith("full:") -> "full"
        lower.startsWith("keyword:") -> "keyword"
        lower.startsWith("regexp:") -> "regexp"
        CustomRules.isAddress(entry) && '/' in entry -> s.get(R.string.routing_sites_kind_subnet)
        CustomRules.isAddress(entry) -> s.get(R.string.routing_sites_kind_ip)
        else -> s.get(R.string.routing_custom_kind_rule)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .testTag("custom-rule-$entry")
            .clip(RoundedCornerShape(18.dp))
            .background(rowBg)
            .hoverable(interaction)
            .padding(start = 10.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(badgeBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(customActionIcon(action), null, Modifier.size(17.dp), tint = badgeFg)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                entry.removePrefix("domain:"),
                style = if (isMono) MonoStyle.copy(fontSize = MaterialTheme.typography.titleSmall.fontSize) else MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                kindLabel,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PanelIconButton(
            icon = Icons.Rounded.Edit,
            contentDescription = s.get(R.string.routing_sites_edit),
            modifier = Modifier.testTag("custom-rule-edit-$entry"),
            size = 32.dp,
            onClick = onStartEdit,
        )
        PanelIconButton(
            icon = Icons.Rounded.Close,
            contentDescription = s.get(R.string.action_delete),
            modifier = Modifier.testTag("custom-rule-remove-$entry"),
            size = 32.dp,
            onClick = onRemove,
        )
    }
}

@Composable
private fun SiteRuleRow(
    m: DesktopModel,
    rule: SiteRule,
    alpha: Float,
    editing: Boolean,
    editDraft: String,
    editError: String?,
    onStartEdit: () -> Unit,
    onDraftChange: (String) -> Unit,
    onCommitEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    if (editing) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        Column(
            Modifier
                .fillMaxWidth()
                .testTag("routing-site-editing-${rule.value}")
                .clip(RoundedCornerShape(18.dp))
                .background(scheme.primaryContainer.copy(alpha = if (isLightTheme()) 0.45f else 0.35f))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    Modifier
                        .weight(1f)
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown) {
                                when (event.key) {
                                    Key.Enter -> { onCommitEdit(); true }
                                    Key.Escape -> { onCancelEdit(); true }
                                    else -> false
                                }
                            } else false
                        },
                ) {
                    GlassField(
                        value = editDraft,
                        onValueChange = onDraftChange,
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("routing-site-edit-input"),
                        isError = editError != null,
                        singleLineHeight = 36.dp,
                        textStyle = MaterialTheme.typography.bodyMedium,
                    )
                }
                PanelIconButton(
                    icon = Icons.Rounded.Check,
                    contentDescription = m.strings.get(R.string.routing_sites_save_item),
                    modifier = Modifier.testTag("routing-site-edit-save"),
                    checked = true,
                    size = 34.dp,
                    onClick = onCommitEdit,
                )
                PanelIconButton(
                    icon = Icons.Rounded.Close,
                    contentDescription = m.strings.get(R.string.action_cancel),
                    modifier = Modifier.testTag("routing-site-edit-cancel"),
                    size = 34.dp,
                    onClick = onCancelEdit,
                )
            }
            if (editError != null) {
                Text(
                    editError,
                    Modifier.padding(start = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.error,
                )
            }
        }
        return
    }

    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val rowBg by animateColorAsState(
        scheme.onSurface.copy(alpha = if (hovered) 0.085f else 0.045f),
        colorTween(),
        label = "site-row-bg",
    )
    val isNetwork = rule is SiteRule.Network
    val kindLabel = when (rule) {
        is SiteRule.Domain -> m.strings.get(R.string.routing_sites_kind_domain)
        is SiteRule.Network -> m.strings.get(if (rule.isSubnet) R.string.routing_sites_kind_subnet else R.string.routing_sites_kind_ip)
    }

    Row(
        Modifier
            .fillMaxWidth()
            .testTag("routing-site-${rule.value}")
            .graphicsLayer { this.alpha = alpha }
            .clip(RoundedCornerShape(18.dp))
            .background(rowBg)
            .hoverable(interaction)
            .padding(start = 10.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(
                    if (isNetwork) scheme.tertiaryContainer.copy(alpha = if (isLightTheme()) 0.78f else 0.55f)
                    else scheme.primaryContainer.copy(alpha = if (isLightTheme()) 0.78f else 0.55f),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (isNetwork) Icons.Rounded.Hub else Icons.Rounded.Language,
                null,
                Modifier.size(18.dp),
                tint = if (isNetwork) scheme.onTertiaryContainer else scheme.onPrimaryContainer,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                rule.value,
                style = if (isNetwork) MonoStyle.copy(fontSize = MaterialTheme.typography.titleSmall.fontSize) else MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                kindLabel,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PanelIconButton(
            icon = Icons.Rounded.Edit,
            contentDescription = m.strings.get(R.string.routing_sites_edit),
            modifier = Modifier.testTag("routing-site-edit-${rule.value}"),
            size = 32.dp,
            onClick = onStartEdit,
        )
        PanelIconButton(
            icon = Icons.Rounded.Close,
            contentDescription = m.strings.get(R.string.routing_sites_remove),
            modifier = Modifier.testTag("routing-site-remove-${rule.value}"),
            size = 32.dp,
            onClick = onRemove,
        )
    }
}

/* ── Bulk Edit Dialog (power-user multi-line paste/edit) ──────────────────────────────────── */

@Composable
private fun BulkSitesDialog(
    m: DesktopModel,
    domains: List<String>,
    networks: List<String>,
    onSave: (List<String>, List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(domains, networks) { mutableStateOf((domains + networks).joinToString("\n")) }
    var error by remember { mutableStateOf<String?>(null) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            Modifier.widthIn(max = 540.dp).fillMaxWidth(0.92f).heightIn(max = 640.dp),
            shape = RoundedCornerShape(Radii.extraLargeIncreased),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Kicker(m.strings.get(R.string.routing_picker_kicker))
                    Text(m.strings.get(R.string.routing_sites_bulk_title), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        m.strings.get(R.string.routing_sites_bulk_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                GlassField(
                    value = draft,
                    onValueChange = { draft = it; error = null },
                    modifier = Modifier.fillMaxWidth().testTag("routing-sites-bulk-input"),
                    placeholder = "example.com\n203.0.113.0/24",
                    singleLine = false,
                    minLines = 8,
                    isError = error != null,
                    textStyle = MonoStyle.copy(fontSize = MaterialTheme.typography.bodyMedium.fontSize),
                )
                if (error != null) {
                    Text(
                        error!!,
                        Modifier.testTag("routing-sites-bulk-error"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text(m.strings.get(R.string.action_cancel)) }
                    AccentButton(m.strings.get(R.string.routing_sites_save_item), Modifier.testTag("routing-sites-bulk-save")) {
                        when (val parsed = RoutingRuleParser.parseBulk(draft)) {
                            is BulkSitesResult.Success -> onSave(parsed.domains, parsed.networks)
                            is BulkSitesResult.Error -> error = m.strings.get(R.string.routing_sites_bulk_error_line, parsed.lineNumber, parsed.token)
                        }
                    }
                }
            }
        }
    }
}

/* ── Shared Routing UI Primitives ─────────────────────────────────────────────────────────── */

private fun directionLabel(m: DesktopModel, mode: SplitMode, enabled: Boolean): String = when {
    !enabled -> m.strings.get(R.string.routing_list_paused)
    mode == SplitMode.ExceptSelected -> m.strings.get(R.string.routing_dir_bypass)
    else -> m.strings.get(R.string.routing_dir_tunnel)
}

@Composable
private fun RuleSectionHeader(
    title: String,
    directionBadge: String,
    count: Int,
    enabled: Boolean,
    switchTag: String,
    showSwitch: Boolean = true,
    onToggleEnabled: (Boolean) -> Unit,
    extraActions: @Composable RowScope.() -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Kicker(
                    directionBadge,
                    color = if (enabled && count > 0) scheme.primary else scheme.onSurfaceVariant,
                )
                if (count > 0) {
                    Text(
                        count.toString(),
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (enabled) scheme.primaryContainer else scheme.onSurface.copy(alpha = 0.08f))
                            .padding(horizontal = 7.dp, vertical = 1.dp),
                        style = MonoStyle.copy(fontSize = 11.sp),
                        color = if (enabled) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
                    )
                }
            }
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            extraActions()
            if (showSwitch) {
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.testTag(switchTag),
                )
            }
        }
    }
}

@Composable
private fun CompactTonalAction(
    text: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val scheme = MaterialTheme.colorScheme
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier.height(38.dp).pressMorph(interaction),
        shape = PillShape,
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = scheme.primaryContainer,
            contentColor = scheme.onPrimaryContainer,
        ),
        interactionSource = interaction,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
    ) {
        Icon(icon, null, Modifier.size(17.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
private fun PausedBanner(text: String) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(scheme.onSurface.copy(alpha = 0.06f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Rounded.PauseCircleOutline, null, Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun QuickAddRow(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .pressMorph(interaction)
            .clip(RoundedCornerShape(14.dp))
            .background(scheme.primaryContainer.copy(alpha = if (isLightTheme()) 0.8f else 0.65f))
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Rounded.AddCircleOutline, null, Modifier.size(18.dp), tint = scheme.onPrimaryContainer)
        Text(text, style = MaterialTheme.typography.labelLarge, color = scheme.onPrimaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SmallFilterChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val scheme = MaterialTheme.colorScheme
    val bg by animateColorAsState(
        if (selected) scheme.primaryContainer else scheme.onSurface.copy(alpha = 0.06f),
        colorTween(),
        label = "small-chip-bg",
    )
    val fg by animateColorAsState(
        if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
        colorTween(),
        label = "small-chip-fg",
    )
    Box(
        modifier
            .semantics { this.selected = selected }
            .pressMorph(interaction)
            .clip(PillShape)
            .background(bg)
            .clickable(interaction, indication = null, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 5.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = fg, maxLines = 1)
    }
}

@Composable
private fun RuleEmptyState(
    icon: ImageVector,
    title: String,
    hint: String?,
    modifier: Modifier = Modifier,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier.padding(horizontal = 16.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        Box(
            Modifier
                .size(44.dp)
                .clip(MaterialShapes.Sunny.toShape())
                .background(scheme.primaryContainer.copy(alpha = if (isLightTheme()) 0.85f else 0.7f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(22.dp), tint = scheme.onPrimaryContainer)
        }
        Text(title, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
        if (hint != null) {
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (actionText != null && onAction != null) {
            Spacer(Modifier.height(4.dp))
            CompactTonalAction(actionText, icon = Icons.Rounded.Add, onClick = onAction)
        }
    }
}
