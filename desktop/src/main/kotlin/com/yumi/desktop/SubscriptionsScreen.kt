package com.yumi.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mydrop.vpn.core.format.daysUntil
import com.mydrop.vpn.core.model.Subscription
import com.mydrop.vpn.core.model.SubscriptionUserInfo
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.ui.components.rememberEmojiText
import com.mydrop.vpn.ui.theme.LocalSemanticColors
import com.mydrop.vpn.ui.theme.MonoStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/* ── Pure helpers (unit-tested) ───────────────────────────────────────────────────────────── */

internal enum class QuotaSeverity { Normal, Warning, Critical, Expired }

internal data class SubscriptionQuotaSummary(
    val usedFraction: Float?,
    val percent: Int?,
    val daysLeft: Long?,
    val isExpired: Boolean,
    val severity: QuotaSeverity,
)

internal object SubscriptionHelpers {

    /**
     * Content-area threshold matching wide windows `>= 980.dp` (after subtracting the dock island
     * and outer window insets: ~126.dp), keeping narrow `860.dp` and compact `680.dp` single-column.
     */
    val TwoColumnContentMinWidth: Dp = 850.dp

    fun shouldUseTwoColumns(contentWidth: Dp, compact: Boolean): Boolean =
        !compact && contentWidth >= TwoColumnContentMinWidth

    /** Extracts a clean display host from a subscription URL, stripping any leading `www.`. */
    fun extractHost(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val host = runCatching { URI(trimmed).host }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        return host.removePrefix("www.").removePrefix("WWW.").lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
    }

    /** Evaluates quota usage, remaining days, and warning/error severity for a subscription. */
    fun evaluateQuota(
        info: SubscriptionUserInfo?,
        nowMillis: Long = System.currentTimeMillis(),
    ): SubscriptionQuotaSummary? {
        if (info == null) return null
        val fraction = info.usedFraction
        val daysLeft = daysUntil(info.expiresAtEpochSeconds, nowMillis)
        if (fraction == null && daysLeft == null) return null

        val isExpired = (info.expiresAtEpochSeconds != null && info.expiresAtEpochSeconds!! * 1000L <= nowMillis) ||
            (daysLeft != null && daysLeft <= 0L)
        val percent = fraction?.let { (it * 100f).roundToInt().coerceIn(0, 100) }
        val severity = when {
            isExpired -> QuotaSeverity.Expired
            fraction != null && fraction >= 0.90f -> QuotaSeverity.Critical
            (daysLeft != null && daysLeft <= 7L) || (fraction != null && fraction >= 0.75f) -> QuotaSeverity.Warning
            else -> QuotaSeverity.Normal
        }
        return SubscriptionQuotaSummary(
            usedFraction = fraction,
            percent = percent,
            daysLeft = daysLeft,
            isExpired = isExpired,
            severity = severity,
        )
    }

    /** Copies text to the system clipboard without throwing in headless test environments. */
    fun copyToClipboard(value: String): Boolean = runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(value), null)
        true
    }.getOrDefault(false)
}

/* ── Shared First-Run Phone Transfer Card (used by ConnectPage) ───────────────────────────── */

@Composable
internal fun TransferCard(m: DesktopModel, onPair: () -> Unit) {
    GlassPanel(Modifier.fillMaxWidth(), shape = TileShape, padding = PaddingValues(20.dp)) {
        Kicker(m.strings.get(R.string.subscriptions_transfer_kicker))
        Text(m.strings.get(R.string.subscriptions_transfer_title), style = MaterialTheme.typography.titleLarge)
        Text(
            m.strings.get(R.string.subscriptions_transfer_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        AccentButton(m.strings.get(R.string.subscriptions_from_phone), icon = Icons.Rounded.QrCodeScanner, onClick = onPair)
    }
}

/* ── Main Subscriptions Screen ────────────────────────────────────────────────────────────── */

@Composable
internal fun SubscriptionsScreen(
    m: DesktopModel,
    onAdd: () -> Unit,
    onPair: () -> Unit,
    copyLink: (String) -> Boolean = SubscriptionHelpers::copyToClipboard,
) {
    val profiles by m.profiles.state.collectAsState()
    val busy by m.busy.collectAsState()
    val compact = LocalCompactLayout.current

    val refreshingIdsFlow = remember { MutableStateFlow<Set<String>>(emptySet()) }
    val refreshProgressFlow = remember { MutableStateFlow<Pair<Int, Int>?>(null) }
    val refreshLock = remember { AtomicBoolean(false) }
    val refreshingIds by refreshingIdsFlow.collectAsState()
    val refreshProgress by refreshProgressFlow.collectAsState()

    var pendingDelete by remember { mutableStateOf<Subscription?>(null) }
    val grid = rememberLazyGridState()

    val subs = profiles.subscriptions
    val enabledCount = remember(subs) { subs.count { it.enabled } }
    val errorCount = remember(subs) { subs.count { it.lastError != null } }
    val visibleServersCount = remember(profiles.nodes, subs) { profiles.visibleNodes.size }
    val manualServersCount = remember(profiles.nodes) { profiles.nodes.count { it.subscriptionId == null } }
    val anyRefreshing = busy || refreshProgress != null || refreshingIds.isNotEmpty()

    fun refreshAllWithProgress() {
        val targets = profiles.subscriptions.filter { it.enabled }
        if (targets.isEmpty() || busy || !refreshLock.compareAndSet(false, true)) return
        refreshProgressFlow.value = 0 to targets.size
        try {
            val job = m.action {
                targets.forEachIndexed { index, sub ->
                    refreshingIdsFlow.update { it + sub.id }
                    try {
                        m.refresh(sub)
                    } finally {
                        refreshingIdsFlow.update { it - sub.id }
                        refreshProgressFlow.value = (index + 1) to targets.size
                    }
                }
            }
            job.invokeOnCompletion {
                refreshingIdsFlow.value = emptySet()
                refreshProgressFlow.value = null
                refreshLock.set(false)
            }
        } catch (t: Throwable) {
            refreshingIdsFlow.value = emptySet()
            refreshProgressFlow.value = null
            refreshLock.set(false)
            throw t
        }
    }

    fun refreshSingle(sub: Subscription) {
        if (busy || !refreshLock.compareAndSet(false, true)) return
        refreshingIdsFlow.update { it + sub.id }
        try {
            val job = m.action {
                m.refresh(sub)
            }
            job.invokeOnCompletion {
                refreshingIdsFlow.update { it - sub.id }
                refreshLock.set(false)
            }
        } catch (t: Throwable) {
            refreshingIdsFlow.update { it - sub.id }
            refreshLock.set(false)
            throw t
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SubscriptionsHeaderIsland(
            m = m,
            compact = compact,
            totalSubs = subs.size,
            enabledSubs = enabledCount,
            errorCount = errorCount,
            visibleServersCount = visibleServersCount,
            manualServersCount = manualServersCount,
            anyRefreshing = anyRefreshing,
            refreshProgress = refreshProgress,
            onRefreshAll = ::refreshAllWithProgress,
            onPair = onPair,
            onAdd = onAdd,
        )

        // Fixed-height progress strip so starting/stopping refresh never jumps cards vertically.
        Box(
            Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(PillShape),
        ) {
            if (anyRefreshing) {
                val progress = refreshProgress
                if (progress != null && progress.second > 0 && progress.first > 0) {
                    LinearProgressIndicator(
                        progress = { (progress.first.toFloat() / progress.second.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxSize().testTag("subs-progress-bar"),
                    )
                } else {
                    LinearProgressIndicator(Modifier.fillMaxSize().testTag("subs-progress-bar"))
                }
            }
        }

        if (subs.isEmpty()) {
            SubscriptionsEmptyState(
                m = m,
                manualServersCount = manualServersCount,
                onAdd = onAdd,
                onPair = onPair,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val columns = if (SubscriptionHelpers.shouldUseTwoColumns(maxWidth, compact)) 2 else 1
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    state = grid,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(end = 12.dp)
                        .testTag("subs-grid"),
                    contentPadding = PaddingValues(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(subs, key = { it.id }) { sub ->
                        SubscriptionCard(
                            m = m,
                            sub = sub,
                            compact = compact,
                            anyRefreshing = anyRefreshing,
                            isRefreshingThis = sub.id in refreshingIds,
                            onRefresh = { refreshSingle(sub) },
                            onCopyLink = copyLink,
                            onRemove = { pendingDelete = sub },
                        )
                    }
                }
                VerticalScrollbar(
                    rememberScrollbarAdapter(grid),
                    Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp),
                )
            }
        }
    }

    pendingDelete?.let { sub ->
        val displayTitle = sub.remoteTitle ?: sub.name
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            modifier = Modifier.testTag("sub-delete-dialog"),
            shape = RoundedCornerShape(Radii.extraLargeIncreased),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = {
                Text(
                    m.strings.get(R.string.subscriptions_delete_confirm_title),
                    style = MaterialTheme.typography.headlineSmall,
                )
            },
            text = {
                Text(
                    m.strings.get(
                        R.string.subscriptions_delete_confirm_body,
                        displayTitle,
                        m.strings.plural(R.plurals.servers, sub.nodeIds.size),
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        m.removeSubscription(sub.id)
                        pendingDelete = null
                    },
                    modifier = Modifier.testTag("sub-delete-confirm"),
                    shape = PillShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(m.strings.get(R.string.action_delete), style = MaterialTheme.typography.labelLarge)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDelete = null },
                    modifier = Modifier.testTag("sub-delete-cancel"),
                ) {
                    Text(m.strings.get(R.string.action_cancel))
                }
            },
        )
    }
}

/* ── Unified Compact Header Island ────────────────────────────────────────────────────────── */

@Composable
private fun SubscriptionsHeaderIsland(
    m: DesktopModel,
    compact: Boolean,
    totalSubs: Int,
    enabledSubs: Int,
    errorCount: Int,
    visibleServersCount: Int,
    manualServersCount: Int,
    anyRefreshing: Boolean,
    refreshProgress: Pair<Int, Int>?,
    onRefreshAll: () -> Unit,
    onPair: () -> Unit,
    onAdd: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val light = isLightTheme()

    val kickerText = when {
        refreshProgress != null && refreshProgress.second > 0 ->
            m.strings.get(R.string.subscriptions_refresh_progress, refreshProgress.first, refreshProgress.second)
        anyRefreshing ->
            m.strings.get(R.string.subscriptions_refreshing)
        totalSubs == 0 ->
            m.strings.get(R.string.subscriptions_kicker_empty)
        else ->
            m.strings.get(
                R.string.subscriptions_kicker_active,
                enabledSubs,
                totalSubs,
                m.strings.plural(R.plurals.servers, visibleServersCount),
            )
    }

    val headerModifier = if (compact) {
        Modifier
            .fillMaxWidth()
            .testTag("page-header")
            .glass(PanelShape, glassTint())
            .padding(horizontal = 14.dp, vertical = 12.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .height(RegularPageHeaderHeight)
            .testTag("page-header")
            .glass(PanelShape, glassTint())
            .padding(horizontal = 20.dp, vertical = 14.dp)
    }
    val controlHeight = if (compact) 40.dp else 44.dp

    BoxWithConstraints(headerModifier) {
        val narrow = compact || maxWidth < 680.dp
        val iconOnlySecondary = maxWidth < 560.dp
        val titleStyle = when {
            compact -> MaterialTheme.typography.displaySmall.copy(fontSize = 22.sp, lineHeight = 26.sp)
            maxWidth < 760.dp -> MaterialTheme.typography.displaySmall.copy(fontSize = 26.sp, lineHeight = 30.sp)
            else -> MaterialTheme.typography.displaySmall.copy(fontSize = 30.sp, lineHeight = 34.sp)
        }
        val subtitleLine = if (manualServersCount > 0) {
            "${m.strings.get(R.string.subscriptions_subtitle)} · ${m.strings.get(R.string.subscriptions_manual_count, manualServersCount)}"
        } else {
            m.strings.get(R.string.subscriptions_subtitle)
        }

        Column(
            Modifier.fillMaxWidth().then(if (!compact) Modifier.fillMaxHeight() else Modifier),
            verticalArrangement = if (compact) Arrangement.spacedBy(10.dp) else Arrangement.SpaceBetween,
        ) {
            // Row 1: Kicker + Title + calm subtitle on left, crisp summary pills on right
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Kicker(
                        kickerText,
                        color = if (anyRefreshing) scheme.primary else scheme.onSurfaceVariant,
                    )
                    Text(
                        m.strings.get(R.string.subscriptions_title),
                        Modifier.testTag("page-title"),
                        style = titleStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!compact) {
                        Text(
                            subtitleLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (!narrow && totalSubs > 0) {
                    Row(
                        Modifier.padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HeaderSummaryPill(
                            text = m.strings.plural(R.plurals.sources, totalSubs),
                            dotColor = if (enabledSubs > 0) semantic.connected else scheme.outline,
                            container = scheme.onSurface.copy(alpha = if (light) 0.06f else 0.08f),
                            contentColor = scheme.onSurface,
                            modifier = Modifier.testTag("subs-summary-sources"),
                        )
                        if (visibleServersCount > 0) {
                            HeaderSummaryPill(
                                text = m.strings.plural(R.plurals.servers, visibleServersCount),
                                icon = Icons.Rounded.Dns,
                                container = scheme.primaryContainer.copy(alpha = if (light) 0.78f else 0.58f),
                                contentColor = scheme.onPrimaryContainer,
                                modifier = Modifier.testTag("subs-summary-servers"),
                            )
                        }
                        if (errorCount > 0) {
                            HeaderSummaryPill(
                                text = m.strings.get(R.string.subscriptions_errors_count, errorCount),
                                icon = Icons.Rounded.CloudOff,
                                container = scheme.errorContainer.copy(alpha = if (light) 0.85f else 0.62f),
                                contentColor = scheme.onErrorContainer,
                                modifier = Modifier.testTag("subs-summary-errors"),
                            )
                        }
                    }
                }
            }

            // Row 2: Live refresh status (when busy) on left + unified action controls on right
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (anyRefreshing && !narrow) {
                    Row(
                        Modifier
                            .weight(1f)
                            .testTag("subs-refresh-status"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LoadingIndicator(Modifier.size(16.dp), color = scheme.primary)
                        Text(
                            kickerText,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }

                // Refresh All
                HeaderTonalActionButton(
                    label = m.strings.get(R.string.subscriptions_refresh_all),
                    tooltip = m.strings.get(R.string.subscriptions_refresh_all),
                    icon = Icons.Rounded.Refresh,
                    height = controlHeight,
                    iconOnly = narrow,
                    busy = anyRefreshing,
                    enabled = enabledSubs > 0 && !anyRefreshing,
                    prominent = false,
                    modifier = Modifier.testTag("subs-refresh-all"),
                    onClick = onRefreshAll,
                )

                // Pair / Transfer from phone
                HeaderTonalActionButton(
                    label = m.strings.get(R.string.subscriptions_from_phone),
                    tooltip = m.strings.get(R.string.subscriptions_from_phone_tooltip),
                    icon = Icons.Rounded.QrCodeScanner,
                    height = controlHeight,
                    iconOnly = iconOnlySecondary,
                    busy = false,
                    enabled = true,
                    prominent = true,
                    modifier = Modifier.testTag("subs-pair-phone"),
                    onClick = onPair,
                )

                // Primary + Add
                HeaderPrimaryActionButton(
                    label = m.strings.get(R.string.action_add),
                    icon = Icons.Rounded.Add,
                    height = controlHeight,
                    compact = narrow,
                    modifier = Modifier.testTag("subs-add"),
                    onClick = onAdd,
                )
            }
        }
    }
}

@Composable
private fun HeaderSummaryPill(
    text: String,
    container: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    dotColor: Color? = null,
    icon: ImageVector? = null,
) {
    Row(
        modifier
            .clip(PillShape)
            .background(container)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (dotColor != null) StateDot(dotColor, 7.dp)
        if (icon != null) Icon(icon, null, Modifier.size(14.dp), tint = contentColor)
        Text(
            text,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = contentColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun HeaderTonalActionButton(
    label: String,
    tooltip: String,
    icon: ImageVector,
    height: Dp,
    iconOnly: Boolean,
    busy: Boolean,
    enabled: Boolean,
    prominent: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    val bg by animateColorAsState(
        when {
            !enabled && !busy -> scheme.onSurface.copy(alpha = 0.05f)
            prominent && hovered -> scheme.primaryContainer.copy(alpha = if (light) 0.96f else 0.84f)
            prominent -> scheme.primaryContainer.copy(alpha = if (light) 0.78f else 0.62f)
            hovered -> scheme.onSurface.copy(alpha = if (light) 0.12f else 0.14f)
            else -> scheme.onSurface.copy(alpha = if (light) 0.07f else 0.09f)
        },
        colorTween(),
        label = "sub-header-tonal-bg",
    )
    val fg = when {
        busy -> scheme.primary
        !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.45f)
        prominent -> scheme.onPrimaryContainer
        else -> scheme.onSurface
    }

    YumiTooltipArea(
        text = tooltip,
        position = TooltipPosition.BelowEndAligned,
    ) {
        Row(
            modifier
                .height(height)
                .then(if (iconOnly) Modifier.width(height) else Modifier)
                .semantics { contentDescription = label }
                .pressMorph(interaction, enabled)
                .clip(PillShape)
                .background(bg)
                .hoverable(interaction)
                .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = if (iconOnly) 0.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
        ) {
            if (busy) {
                LoadingIndicator(Modifier.size(16.dp), color = fg)
            } else {
                Icon(icon, null, Modifier.size(17.dp), tint = fg)
            }
            if (!iconOnly) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = fg, maxLines = 1)
            }
        }
    }
}

@Composable
private fun HeaderPrimaryActionButton(
    label: String,
    icon: ImageVector,
    height: Dp,
    compact: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val corner by animateDpAsState(if (pressed) 22.dp else 16.dp, Springs.press(), label = "sub-add-corner")
    Row(
        modifier
            .height(height)
            .pressMorph(interaction)
            .clip(RoundedCornerShape(corner))
            .background(scheme.primary)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (compact) 14.dp else 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = scheme.onPrimary)
        Text(label, style = MaterialTheme.typography.labelLarge, color = scheme.onPrimary, maxLines = 1)
    }
}

/* ── Empty State ──────────────────────────────────────────────────────────────────────────── */

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubscriptionsEmptyState(
    m: DesktopModel,
    manualServersCount: Int,
    onAdd: () -> Unit,
    onPair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .testTag("subs-empty-state")
            .glass(PanelShape, glassTint())
            .padding(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.widthIn(max = 440.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier
                    .size(56.dp)
                    .clip(MaterialShapes.Sunny.toShape())
                    .background(scheme.primaryContainer.copy(alpha = if (isLightTheme()) 0.88f else 0.72f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Cloud, null, Modifier.size(26.dp), tint = scheme.onPrimaryContainer)
            }
            Text(
                m.strings.get(R.string.subscriptions_empty),
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Text(
                m.strings.get(R.string.subscriptions_empty_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(2.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AccentButton(
                    m.strings.get(R.string.subscriptions_add_link),
                    Modifier.testTag("subs-empty-add"),
                    icon = Icons.Rounded.Add,
                    onClick = onAdd,
                )
                val pairInteraction = remember { MutableInteractionSource() }
                val pairHovered by pairInteraction.collectIsHoveredAsState()
                val pairBg by animateColorAsState(
                    scheme.primaryContainer.copy(
                        alpha = if (isLightTheme()) {
                            if (pairHovered) 0.96f else 0.80f
                        } else {
                            if (pairHovered) 0.84f else 0.64f
                        },
                    ),
                    colorTween(),
                    label = "subs-empty-pair-bg",
                )
                Row(
                    Modifier
                        .height(48.dp)
                        .testTag("subs-empty-pair")
                        .pressMorph(pairInteraction)
                        .clip(PillShape)
                        .background(pairBg)
                        .hoverable(pairInteraction)
                        .clickable(pairInteraction, indication = null, role = Role.Button, onClick = onPair)
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(18.dp), tint = scheme.onPrimaryContainer)
                    Text(
                        m.strings.get(R.string.subscriptions_transfer_from_phone),
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.onPrimaryContainer,
                        maxLines = 1,
                    )
                }
            }
            if (manualServersCount > 0) {
                Text(
                    m.strings.get(R.string.subscriptions_manual_count, manualServersCount),
                    Modifier
                        .clip(PillShape)
                        .background(scheme.onSurface.copy(alpha = 0.06f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MonoStyle.copy(fontSize = 11.5.sp),
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

/* ── Redesigned Subscription Card ─────────────────────────────────────────────────────────── */

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubscriptionCard(
    m: DesktopModel,
    sub: Subscription,
    compact: Boolean,
    anyRefreshing: Boolean,
    isRefreshingThis: Boolean,
    onRefresh: () -> Unit,
    onCopyLink: (String) -> Boolean,
    onRemove: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val light = isLightTheme()

    val displayTitle = remember(sub.remoteTitle, sub.name) {
        sub.remoteTitle?.takeIf { it.isNotBlank() } ?: sub.name
    }
    val host = remember(sub.url) { SubscriptionHelpers.extractHost(sub.url) }
    val quota = remember(sub.userInfo) { SubscriptionHelpers.evaluateQuota(sub.userInfo) }
    val hasError = sub.lastError != null
    val contentAlpha by animateFloatAsState(if (sub.enabled) 1f else 0.58f, colorTween(), label = "sub-content-alpha")

    var copied by remember(sub.id) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }

    val statusDotColor = when {
        !sub.enabled -> scheme.outline
        hasError || quota?.isExpired == true -> scheme.error
        quota?.severity == QuotaSeverity.Warning || quota?.severity == QuotaSeverity.Critical -> semantic.latencyMedium
        else -> semantic.connected
    }
    val statusText = when {
        !sub.enabled -> m.strings.get(R.string.subscriptions_status_paused)
        hasError -> m.strings.get(R.string.subscriptions_status_error)
        else -> m.strings.get(R.string.subscriptions_status_active)
    }
    val statusTextColor = when {
        !sub.enabled -> scheme.onSurfaceVariant
        hasError -> scheme.error
        else -> scheme.onSurfaceVariant
    }

    GlassPanel(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("sub-card-${sub.id}"),
        shape = TileShape,
        padding = PaddingValues(if (compact) 15.dp else 18.dp),
        spacing = 12.dp,
    ) {
        // 1. Header: Title + Status/Host meta on left, clean M3 Switch on right
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .graphicsLayer { alpha = contentAlpha },
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    rememberEmojiText(displayTitle, 16.sp),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        StateDot(statusDotColor, size = 7.dp)
                        Text(
                            statusText,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = statusTextColor,
                            maxLines = 1,
                        )
                    }
                    if (host != null) {
                        Text(
                            host,
                            Modifier
                                .testTag("sub-host-${sub.id}")
                                .weight(1f, fill = false)
                                .clip(RoundedCornerShape(7.dp))
                                .background(scheme.onSurface.copy(alpha = if (light) 0.06f else 0.08f))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                            style = MonoStyle.copy(fontSize = 11.sp),
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Switch(
                checked = sub.enabled,
                onCheckedChange = { m.setSubscriptionEnabled(sub.id, it) },
                modifier = Modifier.testTag("sub-toggle-${sub.id}"),
            )
        }

        // 2. Quota & Expiry inner surface (tonal fill, zero 1dp border)
        Column(
            Modifier
                .fillMaxWidth()
                .graphicsLayer { alpha = contentAlpha }
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.onSurface.copy(alpha = if (light) 0.045f else 0.06f))
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (quota != null) {
                val info = sub.userInfo!!
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (quota.usedFraction != null) {
                        Row(
                            Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                m.strings.get(
                                    R.string.subscriptions_used_of,
                                    m.strings.bytes(info.usedBytes ?: 0L).toString(),
                                    m.strings.bytes(info.totalBytes ?: 0L).toString(),
                                ),
                                Modifier.weight(1f, fill = false),
                                style = MonoStyle.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            quota.percent?.let { pct ->
                                val pctColor = when (quota.severity) {
                                    QuotaSeverity.Expired, QuotaSeverity.Critical -> scheme.error
                                    QuotaSeverity.Warning -> semantic.latencyMedium
                                    QuotaSeverity.Normal -> scheme.onSurfaceVariant
                                }
                                Text(
                                    m.strings.get(R.string.subscriptions_quota_percent, pct),
                                    style = MonoStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = pctColor,
                                    maxLines = 1,
                                )
                            }
                        }
                    } else {
                        Row(
                            Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(Icons.Rounded.AllInclusive, null, Modifier.size(15.dp), tint = scheme.primary)
                            Text(
                                m.strings.get(R.string.subscriptions_unlimited_traffic),
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (quota.daysLeft != null) {
                        val (expiryBg, expiryFg) = when {
                            quota.isExpired ->
                                scheme.errorContainer.copy(alpha = if (light) 0.90f else 0.72f) to scheme.onErrorContainer
                            quota.daysLeft <= 7L ->
                                semantic.latencyMedium.copy(alpha = if (light) 0.16f else 0.20f) to semantic.latencyMedium
                            else ->
                                scheme.onSurface.copy(alpha = if (light) 0.07f else 0.09f) to scheme.onSurfaceVariant
                        }
                        val expiryLabel = if (quota.isExpired) {
                            m.strings.get(R.string.subscriptions_expired)
                        } else {
                            m.strings.get(R.string.subscriptions_days_left, quota.daysLeft)
                        }
                        Text(
                            expiryLabel,
                            Modifier
                                .testTag("sub-expiry-${sub.id}")
                                .clip(PillShape)
                                .background(expiryBg)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = expiryFg,
                            maxLines = 1,
                        )
                    }
                }

                if (quota.usedFraction != null) {
                    val animatedFraction by animateFloatAsState(
                        quota.usedFraction.coerceIn(0f, 1f),
                        Springs.settle(),
                        label = "sub-quota-bar",
                    )
                    val barColor = when (quota.severity) {
                        QuotaSeverity.Expired, QuotaSeverity.Critical -> scheme.error
                        QuotaSeverity.Warning -> semantic.latencyMedium
                        QuotaSeverity.Normal -> scheme.primary
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .testTag("sub-quota-bar-${sub.id}")
                            .clip(PillShape)
                            .background(scheme.onSurface.copy(alpha = if (light) 0.09f else 0.12f)),
                    ) {
                        if (animatedFraction > 0f) {
                            Box(
                                Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(animatedFraction.coerceAtLeast(0.02f))
                                    .clip(PillShape)
                                    .background(barColor),
                            )
                        }
                    }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        Icons.Rounded.AllInclusive,
                        null,
                        Modifier.size(16.dp),
                        tint = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                    )
                    Text(
                        m.strings.get(R.string.subscriptions_no_quota),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // 3. Optional Error Callout
        if (hasError) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .testTag("sub-error-${sub.id}")
                    .clip(RoundedCornerShape(14.dp))
                    .background(scheme.errorContainer.copy(alpha = if (light) 0.80f else 0.56f))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.CloudOff, null, Modifier.size(16.dp), tint = scheme.onErrorContainer)
                Text(
                    sub.lastError!!.takeIf { it.isNotBlank() }
                        ?: m.strings.get(R.string.subscriptions_refresh_failed_fallback),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onErrorContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 4. Stats Row: Server count + Relative last-updated + optional Provider Routing pill
        Row(
            Modifier
                .fillMaxWidth()
                .graphicsLayer { alpha = contentAlpha },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier
                    .testTag("sub-servers-${sub.id}")
                    .clip(RoundedCornerShape(8.dp))
                    .background(scheme.onSurface.copy(alpha = if (light) 0.06f else 0.08f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(Icons.Rounded.Dns, null, Modifier.size(13.dp), tint = scheme.onSurfaceVariant)
                Text(
                    m.strings.plural(R.plurals.servers, sub.nodeIds.size),
                    style = MonoStyle.copy(fontSize = 11.5.sp),
                    color = scheme.onSurface,
                    maxLines = 1,
                )
            }

            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    Icons.Rounded.Schedule,
                    null,
                    Modifier.size(13.dp),
                    tint = scheme.onSurfaceVariant.copy(alpha = 0.78f),
                )
                Text(
                    m.strings.get(R.string.subscriptions_updated_at, m.strings.relativeTime(sub.lastUpdatedEpochMillis)),
                    modifier = Modifier.testTag("sub-updated-${sub.id}"),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (sub.providerRouting?.profiles?.values?.any { !it.isEmpty } == true) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(scheme.tertiaryContainer.copy(alpha = if (light) 0.80f else 0.56f))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.AltRoute,
                        null,
                        Modifier.size(12.dp),
                        tint = scheme.onTertiaryContainer,
                    )
                    Text(
                        m.strings.get(R.string.subscriptions_provider_routing_badge),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                        color = scheme.onTertiaryContainer,
                        maxLines = 1,
                    )
                }
            }
        }

        // 5. Actions Footer: Portal/Billing pills on left + Utility icon buttons on right
        HorizontalDivider(color = scheme.onSurface.copy(alpha = 0.06f))

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FlowRow(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (sub.hasBillingAction) {
                    val urgentRenew = quota?.isExpired == true || hasError
                    SubPortalPillButton(
                        label = m.strings.get(
                            if (urgentRenew) R.string.subscriptions_action_renew
                            else R.string.subscriptions_action_plans,
                        ),
                        icon = Icons.AutoMirrored.Rounded.OpenInNew,
                        accent = urgentRenew,
                        prominent = !urgentRenew,
                        modifier = Modifier.testTag("sub-billing-${sub.id}"),
                        onClick = { m.openSubscriptionBilling(sub.id) },
                    )
                }
                if (sub.webPageUrl != null) {
                    SubPortalPillButton(
                        label = m.strings.get(R.string.subscriptions_action_account),
                        icon = Icons.Rounded.PersonOutline,
                        accent = false,
                        prominent = false,
                        modifier = Modifier.testTag("sub-account-${sub.id}"),
                        onClick = { m.openSubscriptionPortal(sub.id) },
                    )
                }
                if (sub.supportUrl != null) {
                    SubPortalPillButton(
                        label = m.strings.get(R.string.subscriptions_action_support),
                        icon = Icons.Rounded.SupportAgent,
                        accent = false,
                        prominent = false,
                        modifier = Modifier.testTag("sub-support-${sub.id}"),
                        onClick = { m.openSubscriptionSupport(sub.id) },
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                SubCardIconButton(
                    icon = Icons.Rounded.Refresh,
                    label = m.strings.get(R.string.subscriptions_refresh_one),
                    busy = isRefreshingThis,
                    enabled = !anyRefreshing,
                    highlighted = false,
                    destructive = false,
                    modifier = Modifier.testTag("sub-refresh-${sub.id}"),
                    onClick = onRefresh,
                )

                if (sub.url.isNotBlank()) {
                    SubCardIconButton(
                        icon = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        label = m.strings.get(
                            if (copied) R.string.subscriptions_link_copied
                            else R.string.subscriptions_copy_link,
                        ),
                        busy = false,
                        enabled = true,
                        highlighted = copied,
                        destructive = false,
                        modifier = Modifier.testTag("sub-copy-${sub.id}"),
                        onClick = {
                            if (onCopyLink(sub.url)) copied = true
                        },
                    )
                }

                SubCardIconButton(
                    icon = Icons.Rounded.DeleteOutline,
                    label = m.strings.get(R.string.subscriptions_delete),
                    busy = false,
                    enabled = true,
                    highlighted = false,
                    destructive = true,
                    modifier = Modifier.testTag("sub-delete-${sub.id}"),
                    onClick = onRemove,
                )
            }
        }
    }
}

@Composable
private fun SubPortalPillButton(
    label: String,
    icon: ImageVector,
    accent: Boolean,
    prominent: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    val bg by animateColorAsState(
        when {
            accent -> scheme.primary
            prominent && hovered -> scheme.primaryContainer.copy(alpha = if (light) 0.96f else 0.84f)
            prominent -> scheme.primaryContainer.copy(alpha = if (light) 0.80f else 0.64f)
            hovered -> scheme.onSurface.copy(alpha = if (light) 0.12f else 0.14f)
            else -> scheme.onSurface.copy(alpha = if (light) 0.07f else 0.09f)
        },
        colorTween(),
        label = "sub-portal-bg",
    )
    val fg = when {
        accent -> scheme.onPrimary
        prominent -> scheme.onPrimaryContainer
        else -> scheme.onSurface
    }

    Row(
        modifier
            .height(32.dp)
            .pressMorph(interaction)
            .clip(PillShape)
            .background(bg)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, null, Modifier.size(14.dp), tint = fg)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun SubCardIconButton(
    icon: ImageVector,
    label: String,
    busy: Boolean,
    enabled: Boolean,
    highlighted: Boolean,
    destructive: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    val bg by animateColorAsState(
        when {
            highlighted -> scheme.primaryContainer.copy(alpha = if (light) 0.90f else 0.72f)
            hovered && destructive -> scheme.errorContainer.copy(alpha = if (light) 0.90f else 0.74f)
            hovered && enabled -> scheme.primaryContainer.copy(alpha = if (light) 0.88f else 0.70f)
            else -> scheme.onSurface.copy(alpha = if (light) 0.06f else 0.08f)
        },
        colorTween(),
        label = "sub-card-action-bg",
    )
    val fg by animateColorAsState(
        when {
            busy -> scheme.primary
            highlighted -> scheme.onPrimaryContainer
            !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.42f)
            hovered && destructive -> scheme.onErrorContainer
            hovered -> scheme.onPrimaryContainer
            else -> scheme.onSurfaceVariant
        },
        colorTween(),
        label = "sub-card-action-fg",
    )

    YumiTooltipArea(
        text = label,
        position = TooltipPosition.AboveEndAligned,
    ) {
        Box(
            modifier
                .size(32.dp)
                .semantics { contentDescription = label }
                .pressMorph(interaction, enabled && !busy)
                .clip(CircleShape)
                .background(bg)
                .hoverable(interaction)
                .clickable(interaction, indication = null, enabled = enabled && !busy, role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (busy) {
                LoadingIndicator(Modifier.size(15.dp), color = fg)
            } else {
                Icon(icon, null, Modifier.size(16.dp), tint = fg)
            }
        }
    }
}
