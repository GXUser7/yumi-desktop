package com.yumi.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.ProfileState
import com.mydrop.vpn.data.ServerAddressResolver
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.ui.components.rememberEmojiText
import com.mydrop.vpn.ui.theme.MonoStyle
import com.yumi.desktop.model.DesktopSettings
import com.yumi.desktop.model.NetworkAdapter
import com.yumi.desktop.model.Palette
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.model.SplitMode

/* ── Shared Settings composition locals & constants ───────────────────────────────────────── */

internal val LocalShowRecommendedBadges = compositionLocalOf { true }
internal val LocalInitialSettingsScroll = staticCompositionLocalOf { 0 }

private data class FragmentPresetOption(
    val labelRes: Int,
    val length: String,
    val interval: String,
    val maxChunks: String = "",
)

private val DesktopFragmentPresets = listOf(
    FragmentPresetOption(R.string.fragment_preset_gentle, length = "50-100", interval = "2-5"),
    FragmentPresetOption(R.string.fragment_preset_standard, length = "20-50", interval = "2-5"),
    FragmentPresetOption(R.string.fragment_preset_aggressive, length = "10-20", interval = "1-3"),
)

/** Offered subscription refresh intervals: 30 minutes to once a day. */
private val UpdateIntervalEntries = listOf(
    30 to R.string.settings_interval_30m,
    60 to R.string.settings_interval_1h,
    180 to R.string.settings_interval_3h,
    360 to R.string.settings_interval_6h,
    720 to R.string.settings_interval_12h,
    1440 to R.string.settings_interval_1d,
)

/* ── Main Settings Screen ─────────────────────────────────────────────────────────────────── */

@Composable
internal fun SettingsPage(
    m: DesktopModel,
    onInstallUpdate: () -> Unit,
    onOpenLogs: () -> Unit = {},
    onOpenGratitude: () -> Unit = {},
    onOpenRouting: () -> Unit = {},
) {
    val settings by m.settings.settings.collectAsState()
    val desktop by m.desktop.state.collectAsState()
    val profiles by m.profiles.state.collectAsState()
    val status by m.collectUiStatus()
    val adapters by m.adapters.collectAsState()
    var failoverPickerOpen by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { m.refreshAdapters() }

    CompositionLocalProvider(
        LocalShowRecommendedBadges provides settings.showRecommendedBadges,
        LocalSettingsRecommendedLabel provides m.strings.get(R.string.settings_recommended_badge),
    ) {
        val initialScroll = LocalInitialSettingsScroll.current
        val scroll = rememberScrollState(initial = initialScroll)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val compact = LocalCompactLayout.current
            val twoColumn = !compact && maxWidth >= 820.dp
            val gap = if (compact) 10.dp else 12.dp

            Box(Modifier.fillMaxSize()) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(scroll)
                        .padding(end = 14.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    SettingsHeaderIsland(
                        m = m,
                        mode = settings.settingsMode,
                        compact = compact,
                        onSelectMode = { mode ->
                            if (mode != settings.settingsMode) {
                                m.changeSettings({ it.copy(settingsMode = mode) })
                            }
                        },
                    )

                    if (settings.settingsMode == SettingsMode.Simple) {
                        if (twoColumn) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(gap),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(gap)) {
                                    SimpleVpnCard(m, settings, desktop, status, compact, onOpenRouting)
                                    SimpleAutoCareCard(m, settings, desktop, compact)
                                    SimpleMoreCard(m, compact) {
                                        m.changeSettings({ it.copy(settingsMode = SettingsMode.Advanced) })
                                    }
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(gap)) {
                                    AppearanceCard(m, settings, desktop, compact)
                                    UpdatePanel(m, desktop, onInstallUpdate)
                                    DiagnosticsCard(m, compact, onOpenLogs, onOpenGratitude)
                                }
                            }
                        } else {
                            // 1-column mobile Yumi Breeze order: VPN -> Auto care -> Appearance -> Updates -> More -> Diagnostics
                            SimpleVpnCard(m, settings, desktop, status, compact, onOpenRouting)
                            SimpleAutoCareCard(m, settings, desktop, compact)
                            AppearanceCard(m, settings, desktop, compact)
                            UpdatePanel(m, desktop, onInstallUpdate)
                            SimpleMoreCard(m, compact) {
                                m.changeSettings({ it.copy(settingsMode = SettingsMode.Advanced) })
                            }
                            DiagnosticsCard(m, compact, onOpenLogs, onOpenGratitude)
                        }
                    } else {
                        if (twoColumn) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(gap),
                                verticalAlignment = Alignment.Top,
                            ) {
                                // Left column: Appearance, Protection, Behavior, Failover, Diagnostics
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(gap)) {
                                    AppearanceCard(m, settings, desktop, compact)
                                    ProtectionCard(m, settings, desktop, status, compact, onOpenRouting)
                                    BehaviorCard(m, settings, desktop, compact)
                                    FailoverCard(m, settings, profiles.visibleNodes, compact) { failoverPickerOpen = true }
                                    DiagnosticsCard(m, compact, onOpenLogs, onOpenGratitude)
                                }
                                // Right column: Tunnel & DPI, DNS, Latency, GeoDB, Updates
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(gap)) {
                                    TunnelAndDpiCard(m, settings, desktop, adapters, compact)
                                    DnsCard(m, settings, profiles, compact)
                                    LatencyCard(m, settings, compact)
                                    GeoDatabasesCard(m, status, compact)
                                    UpdatePanel(m, desktop, onInstallUpdate)
                                }
                            }
                        } else {
                            // 1-column mobile Yumi Under-the-hood positional order:
                            // Appearance -> Protection/Routing -> Tunnel/DPI -> DNS -> Latency -> Behavior -> Failover -> Geo -> Diagnostics -> Updates
                            AppearanceCard(m, settings, desktop, compact)
                            ProtectionCard(m, settings, desktop, status, compact, onOpenRouting)
                            TunnelAndDpiCard(m, settings, desktop, adapters, compact)
                            DnsCard(m, settings, profiles, compact)
                            LatencyCard(m, settings, compact)
                            BehaviorCard(m, settings, desktop, compact)
                            FailoverCard(m, settings, profiles.visibleNodes, compact) { failoverPickerOpen = true }
                            GeoDatabasesCard(m, status, compact)
                            DiagnosticsCard(m, compact, onOpenLogs, onOpenGratitude)
                            UpdatePanel(m, desktop, onInstallUpdate)
                        }
                    }
                }
                VerticalScrollbar(
                    rememberScrollbarAdapter(scroll),
                    Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                )
            }
        }
    }

    if (failoverPickerOpen) {
        FailoverServersDialog(
            m = m,
            nodes = profiles.visibleNodes,
            latencies = profiles.latencies,
            selectedIds = settings.failoverNodeIds,
            onSave = { chosen ->
                failoverPickerOpen = false
                if (chosen != settings.failoverNodeIds) {
                    m.changeSettings({ it.copy(failoverNodeIds = chosen) })
                }
            },
            onDismiss = { failoverPickerOpen = false },
        )
    }
}

/* ── Header Island with Settings Mode Segmented Switch ────────────────────────────────────── */

@Composable
private fun SettingsHeaderIsland(
    m: DesktopModel,
    mode: SettingsMode,
    compact: Boolean,
    onSelectMode: (SettingsMode) -> Unit,
) {
    val s = m.strings
    val kicker = if (m.isPortable) {
        s.get(R.string.settings_header_kicker_portable, AppVersion)
    } else {
        s.get(R.string.settings_header_kicker, AppVersion)
    }
    val headerModifier = if (compact) {
        Modifier
            .fillMaxWidth()
            .testTag("page-header")
            .glass(PanelShape, glassTint())
            .padding(14.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .heightIn(min = pageHeaderHeight())
            .testTag("page-header")
            .glass(PanelShape, glassTint())
            .padding(horizontal = 22.dp, vertical = 16.dp)
    }

    BoxWithConstraints(headerModifier) {
        val narrowHeader = compact || maxWidth < 660.dp
        val titleStyle = when {
            compact -> pagePosterStyle(compact = true)
            maxWidth < 760.dp -> MaterialTheme.typography.displaySmall.copy(fontSize = 30.sp, lineHeight = 36.sp)
            else -> pagePosterStyle(compact = false, tight = true)
        }
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 12.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Kicker(kicker)
                    Text(
                        s.get(R.string.settings_title),
                        Modifier.testTag("page-title"),
                        style = titleStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!narrowHeader) {
                    Text(
                        s.get(mode.descriptionRes),
                        Modifier.widthIn(max = 420.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            SettingsModeSegmentedControl(
                m = m,
                mode = mode,
                compact = compact,
                onSelect = onSelectMode,
            )

            if (narrowHeader) {
                Text(
                    s.get(mode.descriptionRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SettingsModeSegmentedControl(
    m: DesktopModel,
    mode: SettingsMode,
    compact: Boolean,
    onSelect: (SettingsMode) -> Unit,
) {
    val s = m.strings
    val light = isLightTheme()
    val trackShape = RoundedCornerShape(20.dp)
    val segmentShape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(if (compact) 52.dp else 56.dp)
            .testTag("settings-mode-panel")
            .clip(trackShape)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (light) 0.055f else 0.07f))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SettingsModeSegment(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            segmentTag = "settings-mode-simple",
            shape = segmentShape,
            icon = Icons.Rounded.Spa,
            title = s.get(R.string.settings_mode_simple),
            tooltip = s.get(R.string.settings_mode_simple_tooltip),
            selected = mode == SettingsMode.Simple,
            compact = compact,
            onClick = { onSelect(SettingsMode.Simple) },
        )
        SettingsModeSegment(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            segmentTag = "settings-mode-advanced",
            shape = segmentShape,
            icon = Icons.Rounded.Tune,
            title = s.get(R.string.settings_mode_advanced),
            tooltip = s.get(R.string.settings_mode_advanced_tooltip),
            selected = mode == SettingsMode.Advanced,
            compact = compact,
            onClick = { onSelect(SettingsMode.Advanced) },
        )
    }
}

@Composable
private fun SettingsModeSegment(
    modifier: Modifier,
    segmentTag: String,
    shape: RoundedCornerShape,
    icon: ImageVector,
    title: String,
    tooltip: String,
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
        label = "settings-mode-bg",
    )
    val content by animateColorAsState(
        if (selected) scheme.onPrimary else scheme.onSurface,
        colorTween(),
        label = "settings-mode-fg",
    )
    SettingsTooltip(tooltip, modifier) {
        Row(
            Modifier
                .fillMaxSize()
                .testTag(segmentTag)
                .semantics { this.selected = selected }
                .pressMorph(interaction)
                .clip(shape)
                .background(container)
                .hoverable(interaction)
                .clickable(interaction, indication = null, role = Role.RadioButton, onClick = onClick)
                .padding(horizontal = if (compact) 10.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp, Alignment.CenterHorizontally),
        ) {
            Box(
                Modifier
                    .size(if (compact) 26.dp else 30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (selected) scheme.onPrimary.copy(alpha = 0.16f) else scheme.onSurface.copy(alpha = 0.07f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, Modifier.size(if (compact) 16.dp else 18.dp), tint = content)
            }
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (selected && !compact) {
                Icon(Icons.Rounded.Check, null, Modifier.size(17.dp), tint = content)
            }
        }
    }
}

/* ── Simple («Налегке» / Breeze) Mode Cards ───────────────────────────────────────────────── */

@Composable
private fun SimpleVpnCard(
    m: DesktopModel,
    settings: AppSettings,
    desktop: DesktopSettings,
    status: ServiceStatus,
    compact: Boolean,
    onOpenRouting: () -> Unit,
) {
    val s = m.strings
    SettingsCard(
        title = s.get(R.string.settings_simple_vpn_section),
        icon = Icons.Rounded.Shield,
        compact = compact,
        modifier = Modifier.testTag("settings-simple-vpn-panel"),
    ) {
        SettingsSwitchRow(
            title = s.get(R.string.settings_kill_switch),
            subtitle = s.get(R.string.settings_kill_switch_subtitle),
            checked = desktop.killSwitch,
            tooltip = s.get(R.string.settings_kill_switch_tooltip),
            switchTag = "settings-kill-switch",
            onCheckedChange = { m.changeDesktop(desktop.copy(killSwitch = it), true) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_match_location),
            subtitle = s.get(R.string.settings_match_location_subtitle),
            checked = desktop.matchServerLocation,
            onCheckedChange = { m.changeDesktop(desktop.copy(matchServerLocation = it), true) },
        )
        SystemLocationNote(m, status)
        SettingsSwitchRow(
            title = s.get(R.string.settings_simple_bypass),
            subtitle = s.get(R.string.settings_simple_bypass_subtitle),
            checked = settings.simpleBypassEnabled,
            onCheckedChange = { enabled -> m.changeSettings({ it.withSimpleBypass(enabled) }, true) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_simple_block_ads),
            subtitle = s.get(R.string.settings_simple_block_ads_subtitle),
            checked = settings.blockAds,
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(blockAds = enabled) }, true) },
        )
        RoutingShortcutRow(m, desktop, settings, onOpenRouting)
    }
}

@Composable
private fun SimpleAutoCareCard(
    m: DesktopModel,
    settings: AppSettings,
    desktop: DesktopSettings,
    compact: Boolean,
) {
    val s = m.strings
    SettingsCard(
        title = s.get(R.string.settings_simple_auto_section),
        icon = Icons.Rounded.Bolt,
        compact = compact,
        modifier = Modifier.testTag("settings-simple-auto-panel"),
    ) {
        SettingsSwitchRow(
            title = s.get(R.string.settings_simple_fastest),
            subtitle = s.get(R.string.settings_simple_fastest_subtitle),
            checked = settings.autoSelectFastest,
            tooltip = s.get(R.string.settings_fastest_filter_tooltip),
            switchTag = "settings-fastest-switch",
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(autoSelectFastest = enabled) }) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_simple_failover),
            subtitle = s.get(R.string.settings_simple_failover_subtitle),
            checked = settings.autoFailover,
            tooltip = s.get(R.string.settings_failover_filter_tooltip),
            switchTag = "settings-failover-switch",
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(autoFailover = enabled) }) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_simple_auto_update),
            subtitle = s.get(R.string.settings_simple_auto_update_subtitle),
            checked = settings.simpleAutoUpdateEnabled,
            recommended = true,
            onCheckedChange = { enabled -> m.changeSettings({ it.withSimpleAutoUpdate(enabled) }) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_launch_at_login),
            subtitle = if (m.isPortable) {
                s.get(R.string.settings_launch_at_login_portable)
            } else {
                s.get(R.string.settings_launch_at_login_subtitle)
            },
            checked = desktop.launchAtLogin,
            enabled = !m.isPortable,
            onCheckedChange = { m.changeDesktop(desktop.copy(launchAtLogin = it)) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_connect_on_launch),
            subtitle = s.get(R.string.settings_connect_on_launch_subtitle),
            checked = desktop.connectOnLaunch,
            onCheckedChange = { m.changeDesktop(desktop.copy(connectOnLaunch = it)) },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
        CloseActionSelector(m, desktop)
    }
}

@Composable
private fun SimpleMoreCard(
    m: DesktopModel,
    compact: Boolean,
    onOpenAdvanced: () -> Unit,
) {
    val s = m.strings
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    GlassPanel(
        Modifier
            .fillMaxWidth()
            .testTag("settings-simple-more")
            .pressMorph(interaction)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onOpenAdvanced),
        shape = TileShape,
        tint = glassTint(if (hovered) 0.86f else GlassAlpha),
        padding = PaddingValues(if (compact) 16.dp else 18.dp),
        spacing = 8.dp,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Tune,
                    null,
                    Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    s.get(R.string.settings_simple_more_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    s.get(R.string.settings_simple_more_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                Icons.Rounded.ChevronRight,
                null,
                Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/* ── Shared & Advanced («Под капотом» / Under the hood) Section Cards ─────────────────────── */

@Composable
private fun AppearanceCard(
    m: DesktopModel,
    settings: AppSettings,
    desktop: DesktopSettings,
    compact: Boolean,
) {
    val s = m.strings
    SettingsCard(
        title = s.get(R.string.settings_appearance),
        icon = Icons.Rounded.Palette,
        compact = compact,
        modifier = Modifier.testTag("settings-appearance-panel"),
    ) {
        SettingsSegmentedRow(
            label = s.get(R.string.settings_theme),
            options = ThemeMode.entries,
            selected = settings.themeMode,
            labelOf = { s.get(it.labelRes) },
            onSelect = { mode -> m.changeSettings({ it.copy(themeMode = mode) }) },
        )

        SettingsSegmentedRow(
            label = s.get(R.string.settings_language),
            options = AppLanguage.entries,
            selected = settings.language,
            labelOf = { s.get(it.labelRes) },
            onSelect = { lang -> m.changeSettings({ it.copy(language = lang) }) },
        )

        PalettePickerBlock(m, settings, desktop)

        SettingsSegmentedRow(
            label = s.get(R.string.settings_visualizer),
            options = Visualizer.entries,
            selected = settings.visualizer,
            labelOf = { s.get(it.labelRes) },
            onSelect = { vis -> m.changeSettings({ it.copy(visualizer = vis) }) },
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))

        SettingsSwitchRow(
            title = s.get(R.string.settings_amoled),
            subtitle = s.get(R.string.settings_amoled_subtitle),
            checked = settings.amoled,
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(amoled = enabled) }) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_live_backdrop),
            subtitle = s.get(R.string.settings_live_backdrop_subtitle),
            checked = desktop.liveBackdrop,
            onCheckedChange = { m.changeDesktop(desktop.copy(liveBackdrop = it)) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_show_recommended),
            subtitle = s.get(R.string.settings_show_recommended_subtitle),
            checked = settings.showRecommendedBadges,
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(showRecommendedBadges = enabled) }) },
        )
    }
}

@Composable
private fun ProtectionCard(
    m: DesktopModel,
    settings: AppSettings,
    desktop: DesktopSettings,
    status: ServiceStatus,
    compact: Boolean,
    onOpenRouting: () -> Unit,
) {
    val s = m.strings
    SettingsCard(
        title = s.get(R.string.settings_protection),
        icon = Icons.Rounded.Shield,
        compact = compact,
        modifier = Modifier.testTag("settings-protection-panel"),
    ) {
        SettingsSwitchRow(
            title = s.get(R.string.settings_kill_switch),
            subtitle = s.get(R.string.settings_kill_switch_subtitle),
            checked = desktop.killSwitch,
            tooltip = s.get(R.string.settings_kill_switch_tooltip),
            switchTag = "settings-kill-switch",
            onCheckedChange = { m.changeDesktop(desktop.copy(killSwitch = it), true) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_match_location),
            subtitle = s.get(R.string.settings_match_location_subtitle),
            checked = desktop.matchServerLocation,
            onCheckedChange = { m.changeDesktop(desktop.copy(matchServerLocation = it), true) },
        )
        SystemLocationNote(m, status)
        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
        RoutingShortcutRow(m, desktop, settings, onOpenRouting)
    }
}

@Composable
private fun BehaviorCard(
    m: DesktopModel,
    settings: AppSettings,
    desktop: DesktopSettings,
    compact: Boolean,
) {
    val s = m.strings
    SettingsCard(
        title = s.get(R.string.settings_behaviour),
        icon = Icons.Rounded.Bolt,
        compact = compact,
        modifier = Modifier.testTag("settings-behavior-panel"),
    ) {
        SettingsSwitchRow(
            title = s.get(R.string.settings_fastest),
            subtitle = s.get(R.string.settings_fastest_subtitle),
            checked = settings.autoSelectFastest,
            tooltip = s.get(R.string.settings_fastest_filter_tooltip),
            switchTag = "settings-fastest-switch",
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(autoSelectFastest = enabled) }) },
        )

        CloseActionSelector(m, desktop)

        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))

        SettingsSwitchRow(
            title = s.get(R.string.settings_launch_at_login),
            subtitle = if (m.isPortable) {
                s.get(R.string.settings_launch_at_login_portable)
            } else {
                s.get(R.string.settings_launch_at_login_subtitle)
            },
            checked = desktop.launchAtLogin,
            enabled = !m.isPortable,
            onCheckedChange = { m.changeDesktop(desktop.copy(launchAtLogin = it)) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_connect_on_launch),
            subtitle = s.get(R.string.settings_connect_on_launch_subtitle),
            checked = desktop.connectOnLaunch,
            onCheckedChange = { m.changeDesktop(desktop.copy(connectOnLaunch = it)) },
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))

        SettingsSwitchRow(
            title = s.get(R.string.settings_auto_update),
            subtitle = s.get(R.string.settings_auto_update_subtitle),
            checked = settings.subscriptionAutoUpdate,
            recommended = true,
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(subscriptionAutoUpdate = enabled) }) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_auto_update_on_start),
            subtitle = s.get(R.string.settings_auto_update_on_start_subtitle),
            checked = settings.subscriptionUpdateOnStart,
            recommended = true,
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(subscriptionUpdateOnStart = enabled) }) },
        )

        AnimatedVisibility(
            visible = settings.subscriptionAutoUpdate,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            SettingsDependentGroup {
                ChoiceRow(
                    label = s.get(R.string.settings_interval),
                    options = UpdateIntervalEntries,
                    selected = UpdateIntervalEntries.firstOrNull { it.first == settings.subscriptionUpdateMinutes }
                        ?: UpdateIntervalEntries[3],
                    text = { s.get(it.second) },
                ) { (minutes, _) ->
                    m.changeSettings({ it.copy(subscriptionUpdateMinutes = minutes) })
                }
            }
        }
    }
}

@Composable
private fun FailoverCard(
    m: DesktopModel,
    settings: AppSettings,
    visibleNodes: List<ProxyNode>,
    compact: Boolean,
    onOpenFailoverServers: () -> Unit,
) {
    val s = m.strings
    val visibleIds = remember(visibleNodes) {
        visibleNodes.asSequence().filter { it.settings != ProxySettings.Direct }.mapTo(HashSet()) { it.id }
    }
    val visibleSelected = settings.failoverNodeIds.count { it in visibleIds }
    val hiddenSelected = settings.failoverNodeIds.size - visibleSelected
    SettingsCard(
        title = s.get(R.string.settings_failover_section),
        icon = Icons.Rounded.SwapHoriz,
        compact = compact,
        modifier = Modifier.testTag("settings-failover-panel"),
    ) {
        SettingsSwitchRow(
            title = s.get(R.string.settings_failover),
            subtitle = s.get(R.string.settings_failover_subtitle),
            checked = settings.autoFailover,
            tooltip = s.get(R.string.settings_failover_filter_tooltip),
            switchTag = "settings-failover-switch",
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(autoFailover = enabled) }) },
        )

        AnimatedVisibility(
            visible = settings.autoFailover,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            SettingsDependentGroup(Modifier.testTag("settings-failover-group")) {
                SettingsNavigationRow(
                    title = s.get(R.string.settings_failover_servers),
                    subtitle = when {
                        settings.failoverNodeIds.isEmpty() -> s.get(R.string.settings_failover_auto_filtered)
                        hiddenSelected > 0 -> s.get(R.string.settings_failover_picker_summary_hidden, visibleSelected, hiddenSelected)
                        else -> s.get(R.string.settings_failover_manual, visibleSelected)
                    },
                    icon = Icons.Rounded.Dns,
                    badge = if (settings.failoverNodeIds.isNotEmpty()) settings.failoverNodeIds.size.toString() else null,
                    modifier = Modifier.testTag("settings-failover-servers-row"),
                    onClick = onOpenFailoverServers,
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                SettingsSwitchRow(
                    title = s.get(R.string.settings_return_home),
                    subtitle = s.get(R.string.settings_return_home_subtitle),
                    checked = settings.returnHome,
                    recommended = true,
                    switchTag = "settings-return-home-switch",
                    onCheckedChange = { enabled -> m.changeSettings({ it.copy(returnHome = enabled) }) },
                )
                Text(
                    s.get(R.string.settings_failover_hint_short),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TunnelAndDpiCard(
    m: DesktopModel,
    settings: AppSettings,
    desktop: DesktopSettings,
    adapters: List<NetworkAdapter>,
    compact: Boolean,
) {
    val s = m.strings
    var mtuDraft by remember(settings.mtu) { mutableStateOf(settings.mtu.toString()) }
    var mtuError by remember { mutableStateOf(false) }

    var lengthDraft by remember(settings.fragmentLength) { mutableStateOf(settings.fragmentLength) }
    var intervalDraft by remember(settings.fragmentInterval) { mutableStateOf(settings.fragmentInterval) }
    var maxChunksDraft by remember(settings.fragmentMaxChunks) { mutableStateOf(settings.fragmentMaxChunks) }
    var fragmentError by remember { mutableStateOf(false) }

    val adapterChoices = remember(adapters, desktop.outboundAdapter) {
        (listOf("") + adapters.map { it.name }).let { options ->
            if (desktop.outboundAdapter.isNotEmpty() && desktop.outboundAdapter !in options) options + desktop.outboundAdapter else options
        }.distinct()
    }

    SettingsCard(
        title = s.get(R.string.settings_section_tunnel_dpi),
        icon = Icons.Rounded.Tune,
        compact = compact,
        modifier = Modifier.testTag("settings-tls-fragment-panel"),
        trailing = {
            SettingsTooltip(s.get(R.string.action_refresh), above = true) {
                PanelIconButton(
                    icon = Icons.Rounded.Refresh,
                    contentDescription = s.get(R.string.action_refresh),
                    size = 36.dp,
                ) { m.refreshAdapters() }
            }
        },
    ) {
        SettingsSwitchRow(
            title = s.get(R.string.settings_ipv6_title),
            subtitle = s.get(R.string.settings_ipv6_subtitle),
            checked = settings.enableIpv6,
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(enableIpv6 = enabled) }, true) },
        )
        SettingsSwitchRow(
            title = s.get(R.string.settings_hijack_dns),
            subtitle = s.get(R.string.settings_hijack_dns_subtitle),
            checked = settings.hijackDns,
            recommended = true,
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(hijackDns = enabled) }, true) },
        )

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlassField(
                value = mtuDraft,
                onValueChange = { mtuDraft = it; mtuError = false },
                modifier = Modifier.weight(1f),
                label = "${s.get(R.string.settings_mtu_label)} · ${s.get(R.string.settings_mtu_hint)}",
                placeholder = "1500",
                isError = mtuError,
                singleLineHeight = 44.dp,
            )
            val mtuDirty = mtuDraft.trim() != settings.mtu.toString()
            if (mtuDirty || mtuError) {
                AccentButton(s.get(R.string.action_save)) {
                    val value = mtuDraft.trim().toIntOrNull()
                    if (value == null || value !in 1280..9000) {
                        mtuError = true
                    } else {
                        mtuError = false
                        m.changeSettings({ it.copy(mtu = value) }, true)
                    }
                }
            }
        }
        if (mtuError) {
            Text(
                s.get(R.string.settings_mtu_error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        ChoiceRow(
            label = s.get(R.string.settings_outbound_adapter),
            options = adapterChoices,
            selected = desktop.outboundAdapter,
            text = { name ->
                if (name.isEmpty()) s.get(R.string.settings_outbound_adapter_auto)
                else adapters.firstOrNull { it.name == name }?.let { adapter ->
                    val title = adapter.name + if (adapter.default) " · ${s.get(R.string.settings_outbound_adapter_default_tag)}" else ""
                    if (adapter.address != null) "$title · ${adapter.address}" else title
                } ?: name
            },
        ) { name ->
            m.changeDesktop(desktop.copy(outboundAdapter = name), true)
        }
        Text(
            s.get(R.string.settings_outbound_adapter_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Kicker(s.get(R.string.settings_tls_fingerprint))
            SettingsInfoIcon(s.get(R.string.settings_tls_tooltip))
        }
        Text(
            s.get(R.string.settings_tls_fingerprint_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ChoiceRow(
            label = null,
            options = TlsFingerprintOverride.entries,
            selected = settings.tlsFingerprint,
            text = { s.get(it.labelRes) },
        ) { fp -> m.changeSettings({ it.copy(tlsFingerprint = fp) }, true) }

        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))

        SettingsSegmentedRow(
            label = s.get(R.string.settings_fragment),
            options = FragmentMode.entries,
            selected = settings.fragmentMode,
            labelOf = { s.get(it.labelRes) },
            onSelect = { mode -> m.changeSettings({ it.copy(fragmentMode = mode) }, true) },
        )
        Text(
            s.get(settings.fragmentMode.descriptionRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        AnimatedVisibility(
            visible = settings.fragmentMode != FragmentMode.Off,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            SettingsDependentGroup {
                Kicker(s.get(R.string.settings_fragment_presets))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DesktopFragmentPresets.forEach { preset ->
                        val chosen = settings.fragmentLength == preset.length &&
                            settings.fragmentInterval == preset.interval &&
                            settings.fragmentMaxChunks.trim() == preset.maxChunks.trim()
                        val onClick = {
                            lengthDraft = preset.length
                            intervalDraft = preset.interval
                            maxChunksDraft = preset.maxChunks
                            fragmentError = false
                            m.changeSettings({
                                it.copy(
                                    fragmentLength = preset.length,
                                    fragmentInterval = preset.interval,
                                    fragmentMaxChunks = preset.maxChunks,
                                )
                            }, true)
                            Unit
                        }
                        if (chosen) AccentButton(s.get(preset.labelRes), onClick = onClick)
                        else QuietButton(s.get(preset.labelRes), onClick = onClick)
                    }
                }

                SettingsSegmentedRow(
                    label = s.get(R.string.settings_fragment_scope),
                    options = FragmentScope.entries,
                    selected = settings.fragmentScope,
                    labelOf = { s.get(it.labelRes) },
                    onSelect = { scope -> m.changeSettings({ it.copy(fragmentScope = scope) }, true) },
                )
                Text(
                    s.get(settings.fragmentScope.descriptionRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GlassField(
                        lengthDraft,
                        { lengthDraft = it; fragmentError = false },
                        Modifier.widthIn(min = 140.dp, max = 190.dp),
                        label = s.get(R.string.settings_fragment_length),
                        placeholder = s.get(R.string.settings_fragment_length_hint),
                        isError = fragmentError && !AppSettings.isValidFragmentLength(lengthDraft),
                        singleLineHeight = 42.dp,
                    )
                    GlassField(
                        intervalDraft,
                        { intervalDraft = it; fragmentError = false },
                        Modifier.widthIn(min = 140.dp, max = 190.dp),
                        label = s.get(R.string.settings_fragment_interval),
                        placeholder = s.get(R.string.settings_fragment_interval_hint),
                        isError = fragmentError && !AppSettings.isValidFragmentInterval(intervalDraft),
                        singleLineHeight = 42.dp,
                    )
                    GlassField(
                        maxChunksDraft,
                        { maxChunksDraft = it; fragmentError = false },
                        Modifier.widthIn(min = 140.dp, max = 190.dp),
                        label = s.get(R.string.settings_fragment_max_split),
                        placeholder = s.get(R.string.settings_fragment_max_split_hint),
                        isError = fragmentError && !AppSettings.isValidFragmentMaxChunks(maxChunksDraft),
                        singleLineHeight = 42.dp,
                    )
                }

                if (fragmentError) {
                    Text(
                        listOf(
                            s.get(R.string.settings_fragment_length_error, AppSettings.MIN_FRAGMENT_LENGTH, AppSettings.MAX_FRAGMENT_LENGTH),
                            s.get(R.string.settings_fragment_interval_error, AppSettings.MIN_FRAGMENT_INTERVAL, AppSettings.MAX_FRAGMENT_INTERVAL),
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                AccentButton(s.get(R.string.action_save)) {
                    val len = AppSettings.normalizeRange(lengthDraft, AppSettings.MIN_FRAGMENT_LENGTH, AppSettings.MAX_FRAGMENT_LENGTH)
                    val interval = AppSettings.normalizeRange(intervalDraft, AppSettings.MIN_FRAGMENT_INTERVAL, AppSettings.MAX_FRAGMENT_INTERVAL)
                    val maxChunks = if (maxChunksDraft.isBlank()) "" else AppSettings.normalizeRange(
                        maxChunksDraft,
                        AppSettings.MIN_FRAGMENT_MAX_CHUNKS,
                        AppSettings.MAX_FRAGMENT_MAX_CHUNKS,
                    )
                    if (len == null || interval == null || maxChunks == null) {
                        fragmentError = true
                    } else {
                        lengthDraft = len
                        intervalDraft = interval
                        maxChunksDraft = maxChunks
                        fragmentError = false
                        m.changeSettings({
                            it.copy(fragmentLength = len, fragmentInterval = interval, fragmentMaxChunks = maxChunks)
                        }, true)
                    }
                }
            }
        }
    }
}

@Composable
private fun DnsCard(
    m: DesktopModel,
    settings: AppSettings,
    profiles: ProfileState,
    compact: Boolean,
) {
    val s = m.strings
    var remoteDnsDraft by remember(settings.remoteDns) { mutableStateOf(settings.remoteDns) }
    var directDnsDraft by remember(settings.directDns) { mutableStateOf(settings.directDns) }
    var dohUrlDraft by remember(settings.resolveDohUrl) { mutableStateOf(settings.resolveDohUrl) }
    var newDnsDraft by remember { mutableStateOf("") }
    var newDnsInvalid by remember { mutableStateOf(false) }
    var dnsInvalid by remember { mutableStateOf(false) }

    SettingsCard(
        title = s.get(R.string.settings_dns),
        icon = Icons.Rounded.Dns,
        compact = compact,
        modifier = Modifier.testTag("settings-dns-panel"),
    ) {
        if (settings.providerRouting) {
            Text(
                s.get(R.string.settings_dns_provider_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        GlassField(
            value = remoteDnsDraft,
            onValueChange = { remoteDnsDraft = it; dnsInvalid = false },
            modifier = Modifier.fillMaxWidth(),
            label = s.get(R.string.settings_remote_dns),
            placeholder = s.get(R.string.settings_remote_dns_hint),
            isError = dnsInvalid && validateRemoteDns(remoteDnsDraft) == null,
            singleLineHeight = 44.dp,
        )
        GlassField(
            value = directDnsDraft,
            onValueChange = { directDnsDraft = it; dnsInvalid = false },
            modifier = Modifier.fillMaxWidth(),
            label = s.get(R.string.settings_direct_dns),
            placeholder = s.get(R.string.settings_direct_dns_hint),
            isError = dnsInvalid && directDnsDraft.isNotBlank() && validateRemoteDns(directDnsDraft) == null,
            singleLineHeight = 44.dp,
        )
        Text(
            s.get(R.string.settings_dns_note_no_fallback),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SettingsSwitchRow(
            title = s.get(R.string.settings_resolve_server_doh),
            subtitle = s.get(R.string.settings_resolve_server_doh_subtitle),
            checked = settings.resolveServerAddress,
            recommended = true,
            tooltip = s.get(R.string.settings_doh_tooltip),
            onCheckedChange = { enabled -> m.changeSettings({ it.copy(resolveServerAddress = enabled) }, true) },
        )

        AnimatedVisibility(
            visible = settings.resolveServerAddress,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            SettingsDependentGroup {
                GlassField(
                    value = dohUrlDraft,
                    onValueChange = { dohUrlDraft = it; dnsInvalid = false },
                    modifier = Modifier.fillMaxWidth(),
                    label = s.get(R.string.settings_resolve_doh_url),
                    placeholder = s.get(R.string.settings_resolve_doh_url_hint),
                    isError = dnsInvalid && !ServerAddressResolver.isValidDohUrl(dohUrlDraft),
                    singleLineHeight = 44.dp,
                )
            }
        }

        val dnsDirty = remoteDnsDraft.trim() != settings.remoteDns ||
            directDnsDraft.trim() != settings.directDns ||
            (settings.resolveServerAddress && dohUrlDraft.trim() != settings.resolveDohUrl)

        if (dnsInvalid) {
            Text(
                s.get(R.string.settings_connection_invalid),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (dnsDirty || dnsInvalid) {
            AccentButton(s.get(R.string.settings_save_connection)) {
                val resolver = validateRemoteDns(remoteDnsDraft)
                val directResolver = if (directDnsDraft.isBlank()) AppSettings().directDns else validateRemoteDns(directDnsDraft)
                val validDoh = !settings.resolveServerAddress || ServerAddressResolver.isValidDohUrl(dohUrlDraft)
                if (resolver == null || directResolver == null || !validDoh) {
                    dnsInvalid = true
                } else {
                    dnsInvalid = false
                    if (resolver != settings.remoteDns) m.selectDnsProfile(null)
                    m.changeSettings({
                        it.copy(
                            remoteDns = resolver,
                            directDns = directResolver,
                            resolveDohUrl = if (settings.resolveServerAddress) dohUrlDraft.trim() else it.resolveDohUrl,
                        )
                    }, true)
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Kicker(s.get(R.string.settings_dns_resolvers))
            DnsSelectableRow(
                title = s.get(R.string.settings_dns_from_settings),
                subtitle = settings.remoteDns,
                badge = null,
                selected = profiles.selectedDnsId == null,
                onSelect = { m.selectDnsProfile(null) },
                onDelete = null,
                deleteLabel = s.get(R.string.action_delete),
            )
            profiles.dnsProfiles.forEach { profile ->
                DnsSelectableRow(
                    title = profile.name,
                    subtitle = profile.url,
                    badge = profile.kind,
                    selected = profiles.selectedDnsId == profile.id,
                    onSelect = { m.selectDnsProfile(profile.id) },
                    onDelete = { m.removeDnsProfile(profile.id) },
                    deleteLabel = s.get(R.string.action_delete),
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GlassField(
                    value = newDnsDraft,
                    onValueChange = { newDnsDraft = it; newDnsInvalid = false },
                    modifier = Modifier.weight(1f),
                    placeholder = "https://dns.google/dns-query · sdns://…",
                    isError = newDnsInvalid,
                    singleLineHeight = 44.dp,
                )
                QuietButton(s.get(R.string.action_add), icon = Icons.Rounded.Add, enabled = newDnsDraft.isNotBlank()) {
                    if (m.addDnsProfile(newDnsDraft)) {
                        newDnsDraft = ""
                        newDnsInvalid = false
                    } else {
                        newDnsInvalid = true
                    }
                }
            }
        }
    }
}

@Composable
private fun LatencyCard(
    m: DesktopModel,
    settings: AppSettings,
    compact: Boolean,
) {
    val s = m.strings
    var probeUrlDraft by remember(settings.probeUrl) { mutableStateOf(settings.probeUrl) }
    var probeTimeoutDraft by remember(settings.probeTimeoutMillis) { mutableStateOf(settings.probeTimeoutMillis.toString()) }
    var probeError by remember { mutableStateOf(false) }

    SettingsCard(
        title = s.get(R.string.settings_latency),
        icon = Icons.Rounded.NetworkPing,
        compact = compact,
        modifier = Modifier.testTag("settings-latency-panel"),
    ) {
        SettingsSegmentedRow(
            label = null,
            options = PingMode.entries,
            selected = settings.pingMode,
            labelOf = { s.get(it.labelRes) },
            onSelect = { mode -> m.changeSettings({ it.copy(pingMode = mode) }) },
        )
        Text(
            s.get(settings.pingMode.descriptionRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            s.get(R.string.settings_quic_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        GlassField(
            value = probeUrlDraft,
            onValueChange = { probeUrlDraft = it; probeError = false },
            modifier = Modifier.fillMaxWidth(),
            label = s.get(R.string.settings_probe_url),
            placeholder = s.get(R.string.settings_probe_url_hint),
            isError = probeError && !ProbeTargets.isValidProbeUrl(probeUrlDraft),
            singleLineHeight = 44.dp,
        )
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlassField(
                value = probeTimeoutDraft,
                onValueChange = { probeTimeoutDraft = it; probeError = false },
                modifier = Modifier.weight(1f),
                label = s.get(R.string.settings_probe_timeout),
                placeholder = s.get(R.string.settings_probe_timeout_hint),
                isError = probeError && (probeTimeoutDraft.trim().toIntOrNull() !in AppSettings.MIN_PROBE_TIMEOUT_MILLIS..AppSettings.MAX_PROBE_TIMEOUT_MILLIS),
                singleLineHeight = 44.dp,
            )
            AccentButton(s.get(R.string.action_save)) {
                val timeout = probeTimeoutDraft.trim().toIntOrNull()
                if (!ProbeTargets.isValidProbeUrl(probeUrlDraft) ||
                    timeout == null ||
                    timeout !in AppSettings.MIN_PROBE_TIMEOUT_MILLIS..AppSettings.MAX_PROBE_TIMEOUT_MILLIS
                ) {
                    probeError = true
                } else {
                    probeError = false
                    m.changeSettings({ it.copy(probeUrl = probeUrlDraft.trim(), probeTimeoutMillis = timeout) })
                }
            }
        }
        if (probeError) {
            Text(
                s.get(R.string.settings_probe_url_error) + " · " + s.get(R.string.settings_probe_timeout_error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun GeoDatabasesCard(
    m: DesktopModel,
    status: ServiceStatus,
    compact: Boolean,
) {
    val s = m.strings
    val unavailable = status.state == "unavailable"
    SettingsCard(
        title = s.get(R.string.settings_geo),
        icon = Icons.Rounded.Public,
        compact = compact,
        modifier = Modifier.testTag("settings-geo-panel"),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    when {
                        unavailable -> s.get(R.string.routing_geo_unavailable)
                        status.geoUpdating -> s.get(R.string.routing_geo_updating)
                        status.geoReady -> s.get(R.string.settings_geo_ready)
                        else -> s.get(R.string.settings_geo_missing)
                    },
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    when {
                        !status.geoError.isNullOrBlank() -> s.get(R.string.routing_geo_failed, status.geoError.orEmpty())
                        status.geoUpdating -> s.get(R.string.settings_geo_updating_desc)
                        status.geoReady && status.geoBytes > 0L -> s.get(R.string.settings_geo_size, s.bytes(status.geoBytes).toString())
                        status.geoReady -> s.get(R.string.settings_geo_ready)
                        else -> s.get(R.string.settings_geo_missing_subtitle)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (!status.geoError.isNullOrBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (status.geoUpdating) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            } else {
                QuietButton(
                    text = s.get(if (status.geoReady) R.string.settings_geo_update else R.string.settings_geo_download),
                    icon = if (status.geoReady) Icons.Rounded.Refresh else Icons.Rounded.Download,
                    enabled = !unavailable,
                ) { m.updateGeo() }
            }
        }
    }
}

@Composable
private fun DiagnosticsCard(
    m: DesktopModel,
    compact: Boolean,
    onOpenLogs: () -> Unit,
    onOpenGratitude: () -> Unit,
) {
    val s = m.strings
    SettingsCard(
        title = s.get(R.string.settings_diagnostics),
        icon = Icons.Rounded.BugReport,
        compact = compact,
        modifier = Modifier.testTag("settings-diagnostics-panel"),
    ) {
        SettingsNavigationRow(
            title = s.get(R.string.settings_logs),
            subtitle = s.get(R.string.settings_logs_subtitle),
            icon = Icons.AutoMirrored.Rounded.Article,
            modifier = Modifier.testTag("open-logs-button"),
            onClick = onOpenLogs,
        )
        SettingsNavigationRow(
            title = s.get(R.string.settings_gratitude_title),
            subtitle = s.plural(R.plurals.settings_gratitude_subtitle, 6),
            icon = Icons.Rounded.Favorite,
            modifier = Modifier.testTag("open-gratitude-button"),
            onClick = onOpenGratitude,
        )
    }
}

/* ── Dedicated Controls (Close X, Routing Shortcut, Palette, DNS Row, Failover Dialog) ────── */

@Composable
private fun CloseActionSelector(
    m: DesktopModel,
    desktop: DesktopSettings,
) {
    val s = m.strings
    Column(
        Modifier.fillMaxWidth().testTag("settings-close-action-panel"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(s.get(R.string.settings_close_action), style = MaterialTheme.typography.titleMedium)
            SettingsInfoIcon(s.get(R.string.settings_close_action_tooltip))
        }
        val light = isLightTheme()
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val showIcons = maxWidth >= 360.dp
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (light) 0.055f else 0.07f))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CloseActionSegment(
                    modifier = Modifier.weight(1f).testTag("settings-close-tray"),
                    label = s.get(R.string.settings_close_action_tray),
                    icon = if (showIcons) Icons.Rounded.VisibilityOff else null,
                    selected = desktop.minimizeToTrayOnClose,
                    onClick = { m.changeDesktop(desktop.copy(minimizeToTrayOnClose = true)) },
                )
                CloseActionSegment(
                    modifier = Modifier.weight(1f).testTag("settings-close-quit"),
                    label = s.get(R.string.settings_close_action_quit),
                    icon = if (showIcons) Icons.Rounded.PowerSettingsNew else null,
                    selected = !desktop.minimizeToTrayOnClose,
                    onClick = { m.changeDesktop(desktop.copy(minimizeToTrayOnClose = false)) },
                )
            }
        }
        Text(
            s.get(if (desktop.minimizeToTrayOnClose) R.string.settings_close_action_tray_hint else R.string.settings_close_action_quit_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CloseActionSegment(
    modifier: Modifier,
    label: String,
    icon: ImageVector?,
    selected: Boolean,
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
        label = "close-action-bg",
    )
    val content by animateColorAsState(
        if (selected) scheme.onPrimary else scheme.onSurface,
        colorTween(),
        label = "close-action-fg",
    )
    Row(
        modifier
            .heightIn(min = 38.dp)
            .semantics { this.selected = selected }
            .pressMorph(interaction)
            .clip(RoundedCornerShape(12.dp))
            .background(container)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(16.dp), tint = content)
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RoutingShortcutRow(
    m: DesktopModel,
    desktop: DesktopSettings,
    settings: AppSettings,
    onOpenRouting: () -> Unit,
) {
    val s = m.strings
    val modeText = s.get(
        if (desktop.splitMode == SplitMode.ExceptSelected) R.string.routing_mode_except_title
        else R.string.routing_mode_only_title,
    )
    val count = desktop.activeRules().activeRuleCount + settings.customRules.size
    val subtitle = if (count > 0) {
        s.get(R.string.settings_routing_shortcut_summary, modeText, s.plural(R.plurals.routing_rules_count, count))
    } else {
        modeText
    }
    SettingsNavigationRow(
        title = s.get(R.string.settings_routing_shortcut),
        subtitle = subtitle,
        icon = Icons.AutoMirrored.Rounded.AltRoute,
        badge = if (count > 0) count.toString() else null,
        modifier = Modifier.testTag("settings-routing-shortcut"),
        onClick = onOpenRouting,
    )
}

@Composable
private fun SystemLocationNote(m: DesktopModel, status: ServiceStatus) {
    val s = m.strings
    if (status.sysNote.isNotEmpty()) {
        Text(
            s.get(R.string.settings_sys_note_error, status.sysNote),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
        )
    } else if (status.sysTimezone.isNotEmpty()) {
        Text(
            s.get(R.string.settings_sys_timezone, status.sysTimezone),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The 15 named palettes as swatches in each scheme's own accent. The chosen one turns into a
 * 9-sided expressive cookie with a checkmark.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PalettePickerBlock(m: DesktopModel, settings: AppSettings, desktop: DesktopSettings) {
    val dark = isDark(settings)
    Column(
        Modifier.fillMaxWidth().testTag("palette-picker"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Kicker("${m.strings.get(R.string.settings_palette)} · ${m.text(desktop.palette.ru, desktop.palette.en)}")
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Palette.entries.forEach { option ->
                val scheme = remember(option, dark) { option.scheme(dark) }
                val chosen = option == desktop.palette
                val interaction = remember { MutableInteractionSource() }
                val size by animateDpAsState(if (chosen) 46.dp else 38.dp, Springs.toggle(), label = "swatch")
                val label = m.text(option.ru, option.en)
                Column(
                    Modifier
                        .width(68.dp)
                        .testTag("palette-${option.name}")
                        .pressMorph(interaction)
                        .clip(RoundedCornerShape(14.dp))
                        .semantics { selected = chosen; contentDescription = label }
                        .clickable(interaction, indication = null, role = Role.RadioButton) {
                            m.changeDesktop(desktop.copy(palette = option))
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(Modifier.size(46.dp), contentAlignment = Alignment.Center) {
                        Box(
                            Modifier
                                .size(size)
                                .clip(if (chosen) MaterialShapes.Cookie9Sided.toShape() else CircleShape)
                                .background(scheme.primary),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (chosen) Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = scheme.onPrimary)
                        }
                    }
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (chosen) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun DnsSelectableRow(
    title: String,
    subtitle: String,
    badge: String?,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?,
    deleteLabel: String,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RowShape)
            .background(
                if (selected) scheme.primaryContainer.copy(alpha = 0.50f)
                else scheme.onSurface.copy(alpha = 0.05f),
            )
            .clickable(onClick = onSelect)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (selected) {
            Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = scheme.primary)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (badge != null) {
            Plate(badge)
        }
        if (onDelete != null) {
            PanelIconButton(Icons.Rounded.DeleteOutline, deleteLabel, size = 34.dp, onClick = onDelete)
        }
    }
}

@Composable
private fun FailoverServersDialog(
    m: DesktopModel,
    nodes: List<ProxyNode>,
    latencies: Map<String, LatencyResult>,
    selectedIds: Set<String>,
    onSave: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val s = m.strings
    var draft by remember(selectedIds) { mutableStateOf(selectedIds) }
    var search by remember { mutableStateOf("") }
    val eligible = remember(nodes) { nodes.filter { it.settings != ProxySettings.Direct } }
    val visibleIds = remember(eligible) { eligible.mapTo(HashSet()) { it.id } }
    val visibleSelectedCount = draft.count { it in visibleIds }
    val hiddenSelectedCount = draft.size - visibleSelectedCount
    val filtered = remember(eligible, search) {
        val q = search.trim().lowercase()
        if (q.isEmpty()) eligible else eligible.filter {
            it.name.lowercase().contains(q) || it.server.lowercase().contains(q) || it.protocol.label.lowercase().contains(q)
        }
    }
    val listState = rememberLazyListState()

    Dialog(onDismissRequest = onDismiss) {
        GlassPanel(
            Modifier
                .widthIn(min = 440.dp, max = 580.dp)
                .heightIn(max = 640.dp)
                .testTag("failover-servers-dialog"),
            padding = PaddingValues(20.dp),
            spacing = 12.dp,
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.SwapHoriz, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                Column(Modifier.weight(1f)) {
                    Text(s.get(R.string.settings_failover_servers), style = MaterialTheme.typography.titleLarge)
                    Text(
                        when {
                            draft.isEmpty() -> s.get(R.string.failover_automatic)
                            hiddenSelectedCount > 0 -> s.get(
                                R.string.settings_failover_picker_summary_hidden,
                                visibleSelectedCount,
                                hiddenSelectedCount,
                            )
                            else -> s.get(R.string.settings_failover_manual, visibleSelectedCount)
                        },
                        modifier = Modifier.testTag("failover-servers-summary"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                PanelIconButton(Icons.Rounded.Close, s.get(R.string.action_close), size = 36.dp, onClick = onDismiss)
            }

            Text(
                s.get(R.string.failover_explanation, FailoverGroup.MAX_GROUP),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (eligible.isNotEmpty()) {
                GlassField(
                    value = search,
                    onValueChange = { search = it },
                    modifier = Modifier.fillMaxWidth().testTag("failover-servers-search"),
                    placeholder = s.get(R.string.settings_failover_picker_search),
                    leading = Icons.Rounded.Search,
                    singleLineHeight = 42.dp,
                    trailing = if (search.isNotEmpty()) {
                        {
                            PanelIconButton(Icons.Rounded.Close, s.get(R.string.action_clear), size = 28.dp) { search = "" }
                        }
                    } else null,
                )
            }

            if (eligible.isEmpty()) {
                Text(
                    s.get(R.string.failover_no_servers),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (filtered.isEmpty()) {
                Column(
                    Modifier
                        .heightIn(min = 140.dp)
                        .fillMaxWidth()
                        .testTag("failover-servers-empty-search")
                        .padding(vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                ) {
                    Icon(
                        Icons.Rounded.SearchOff,
                        contentDescription = null,
                        modifier = Modifier.size(26.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        s.get(R.string.servers_empty_filtered),
                        style = MaterialTheme.typography.titleSmall,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        s.get(R.string.servers_empty_filtered_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                Box(Modifier.weight(1f, fill = false).heightIn(min = 140.dp, max = 340.dp).fillMaxWidth()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().padding(end = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(filtered, key = { it.id }) { node ->
                            val checked = node.id in draft
                            val latency = latencies[node.id]
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RowShape)
                                    .background(
                                        if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                        else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
                                    )
                                    .clickable {
                                        draft = if (checked) draft - node.id else draft + node.id
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { isChecked ->
                                        draft = if (isChecked) draft + node.id else draft - node.id
                                    },
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        rememberEmojiText(node.name, 14.sp),
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Plate(node.protocol.label)
                                        if (latency != null) {
                                            Text(
                                                if (latency.failed) s.get(R.string.servers_latency_failed)
                                                else s.get(R.string.servers_latency_value, latency.millis),
                                                style = MonoStyle.copy(fontSize = 11.sp),
                                                color = if (latency.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    VerticalScrollbar(
                        rememberScrollbarAdapter(listState),
                        Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (draft.isNotEmpty()) {
                    TextButton(onClick = { draft = emptySet() }) {
                        Text(s.get(R.string.failover_clear_selection))
                    }
                } else {
                    Spacer(Modifier.width(1.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onDismiss) { Text(s.get(R.string.action_cancel)) }
                    AccentButton(s.get(R.string.settings_failover_picker_done)) { onSave(draft) }
                }
            }
        }
    }
}

/* ── M3 Expressive Settings Building Blocks ───────────────────────────────────────────────── */

@Composable
private fun SettingsCard(
    title: String,
    icon: ImageVector,
    compact: Boolean,
    modifier: Modifier = Modifier,
    kicker: String? = null,
    trailing: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    GlassPanel(
        modifier = modifier.fillMaxWidth(),
        shape = PanelShape,
        padding = PaddingValues(if (compact) 16.dp else 20.dp),
        spacing = if (compact) 10.dp else 12.dp,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (kicker != null) Kicker(kicker)
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = trailing,
            )
        }
        content()
    }
}

@Composable
private fun SettingsDependentGroup(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val light = isLightTheme()
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radii.medium))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (light) 0.045f else 0.065f))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsSwitchRow(
    title: String,
    checked: Boolean,
    subtitle: String? = null,
    recommended: Boolean = false,
    tooltip: String? = null,
    enabled: Boolean = true,
    switchTag: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val showBadge = recommended && LocalShowRecommendedBadges.current
    val alpha = if (enabled) 1f else 0.55f
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(interaction, indication = null, enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (showBadge || tooltip != null) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
                    )
                    if (showBadge) {
                        RecommendedPill()
                    }
                    if (tooltip != null) {
                        SettingsInfoIcon(tooltip)
                    }
                }
            } else {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
                )
            }
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            interactionSource = interaction,
            modifier = if (switchTag != null) Modifier.testTag(switchTag) else Modifier,
        )
    }
}

@Composable
private fun RecommendedPill() {
    val text = LocalSettingsRecommendedLabel.current
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

internal val LocalSettingsRecommendedLabel = compositionLocalOf { "Рекомендуется" }

@Composable
private fun <T> SettingsSegmentedRow(
    label: String?,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
) {
    val light = isLightTheme()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (label != null) Kicker(label)
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = if (light) 0.055f else 0.07f))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { option ->
                val chosen = option == selected
                val interaction = remember { MutableInteractionSource() }
                val hovered by interaction.collectIsHoveredAsState()
                val scheme = MaterialTheme.colorScheme
                val container by animateColorAsState(
                    when {
                        chosen -> scheme.primary
                        hovered -> scheme.onSurface.copy(alpha = 0.06f)
                        else -> Color.Transparent
                    },
                    colorTween(),
                    label = "seg-bg",
                )
                val content by animateColorAsState(
                    if (chosen) scheme.onPrimary else scheme.onSurface,
                    colorTween(),
                    label = "seg-fg",
                )
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 36.dp)
                        .semantics { this.selected = chosen }
                        .pressMorph(interaction)
                        .clip(RoundedCornerShape(12.dp))
                        .background(container)
                        .hoverable(interaction)
                        .clickable(interaction, indication = null, role = Role.RadioButton) { onSelect(option) }
                        .padding(horizontal = 8.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        labelOf(option),
                        style = MaterialTheme.typography.labelMedium,
                        color = content,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsNavigationRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    badge: String? = null,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .pressMorph(interaction)
            .clip(RowShape)
            .background(scheme.onSurface.copy(alpha = if (hovered) 0.09f else 0.055f))
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (badge != null) {
            Plate(badge, loud = true)
        }
        Icon(Icons.Rounded.ChevronRight, null, Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
    }
}

@Composable
private fun SettingsInfoIcon(tooltip: String) {
    SettingsTooltip(tooltip) {
        Box(
            Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.AutoMirrored.Outlined.HelpOutline,
                contentDescription = tooltip,
                modifier = Modifier.size(13.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
internal val SettingsTooltipPlacement = TooltipPlacement.ComponentRect(
    anchor = Alignment.BottomCenter,
    alignment = Alignment.BottomCenter,
    offset = DpOffset(0.dp, 6.dp),
)

@OptIn(ExperimentalFoundationApi::class)
internal val SettingsTooltipAbovePlacement = TooltipPlacement.ComponentRect(
    anchor = Alignment.TopCenter,
    alignment = Alignment.TopCenter,
    offset = DpOffset(0.dp, (-6).dp),
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SettingsTooltip(
    text: String,
    modifier: Modifier = Modifier,
    above: Boolean = false,
    content: @Composable () -> Unit,
) {
    TooltipArea(
        tooltip = {
            val light = isLightTheme()
            val scheme = MaterialTheme.colorScheme
            val container = if (light) scheme.inverseSurface.copy(alpha = 0.94f) else scheme.surfaceContainerHighest.copy(alpha = 0.94f)
            val ink = if (light) scheme.inverseOnSurface else scheme.onSurface
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = container,
                shadowElevation = 6.dp,
            ) {
                Text(
                    text,
                    Modifier.widthIn(max = 300.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelSmall.copy(lineHeight = 15.sp),
                    color = ink,
                )
            }
        },
        modifier = modifier,
        delayMillis = 500,
        tooltipPlacement = if (above) SettingsTooltipAbovePlacement else SettingsTooltipPlacement,
        content = content,
    )
}
