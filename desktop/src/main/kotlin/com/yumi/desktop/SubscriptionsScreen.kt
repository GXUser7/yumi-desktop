package com.yumi.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import com.mydrop.vpn.ui.theme.KickerStyle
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

/* ── Unified Calm M3E Header Island ───────────────────────────────────────────────────────── */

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
    val pausedSubs = (totalSubs - enabledSubs).coerceAtLeast(0)

    val kickerText = when {
        refreshProgress != null && refreshProgress.second > 0 ->
            m.strings.get(R.string.subscriptions_refresh_progress, refreshProgress.first, refreshProgress.second)
        anyRefreshing ->
            m.strings.get(R.string.subscriptions_refreshing)
        totalSubs == 0 ->
            m.strings.get(R.string.subscriptions_kicker_empty)
        else ->
            buildList {
                add(m.strings.plural(R.plurals.sources, totalSubs))
                add(m.strings.plural(R.plurals.servers, visibleServersCount))
                if (pausedSubs > 0) {
                    add("${m.strings.get(R.string.routing_list_paused)}: $pausedSubs")
                }
            }.joinToString(" · ")
    }

    val headerModifier = Modifier
        .fillMaxWidth()
        .testTag("page-header")
        .glass(PanelShape, glassTint())
        .padding(
            horizontal = if (compact) 16.dp else 22.dp,
            vertical = if (compact) 12.dp else 16.dp,
        )
    val controlHeight = if (compact) 40.dp else 42.dp

    BoxWithConstraints(headerModifier) {
        val stackActions = compact || maxWidth < 740.dp
        val iconOnlyRefresh = stackActions && maxWidth < 520.dp
        val iconOnlyPair = stackActions && maxWidth < 420.dp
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

        val titleBlock: @Composable (Modifier) -> Unit = { blockModifier ->
            Column(blockModifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = if (anyRefreshing) Modifier.testTag("subs-refresh-status") else Modifier,
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (anyRefreshing) {
                        LoadingIndicator(Modifier.size(13.dp), color = scheme.primary)
                    }
                    Kicker(
                        text = kickerText,
                        modifier = Modifier.weight(1f, fill = false),
                        color = if (anyRefreshing) scheme.primary else scheme.onSurfaceVariant,
                    )
                    if (!anyRefreshing && errorCount > 0) {
                        Text(
                            "·",
                            style = KickerStyle,
                            color = scheme.onSurfaceVariant.copy(alpha = 0.50f),
                            maxLines = 1,
                        )
                        Kicker(
                            text = m.strings.get(R.string.subscriptions_errors_count, errorCount),
                            modifier = Modifier.testTag("subs-summary-errors"),
                            color = scheme.error,
                        )
                    }
                }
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
        }

        val actionsBlock: @Composable () -> Unit = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                YumiTooltipArea(
                    text = m.strings.get(R.string.subscriptions_refresh_all),
                    position = TooltipPosition.BelowEndAligned,
                ) {
                    SquareToolbarButton(
                        icon = Icons.Rounded.Refresh,
                        contentDescription = m.strings.get(R.string.subscriptions_refresh_all),
                        onClick = onRefreshAll,
                        modifier = Modifier.testTag("subs-refresh-all"),
                        label = if (iconOnlyRefresh) null else m.strings.get(R.string.subscriptions_refresh_all),
                        size = controlHeight,
                        tonal = false,
                        enabled = enabledSubs > 0 && !anyRefreshing,
                    )
                }

                YumiTooltipArea(
                    text = m.strings.get(R.string.subscriptions_from_phone_tooltip),
                    position = TooltipPosition.BelowEndAligned,
                ) {
                    SquareToolbarButton(
                        icon = Icons.Rounded.QrCodeScanner,
                        contentDescription = m.strings.get(R.string.subscriptions_from_phone),
                        onClick = onPair,
                        modifier = Modifier.testTag("subs-pair-phone"),
                        label = if (iconOnlyPair) null else m.strings.get(R.string.subscriptions_from_phone),
                        size = controlHeight,
                        tonal = true,
                    )
                }

                HeaderPrimaryActionButton(
                    label = m.strings.get(R.string.action_add),
                    icon = Icons.Rounded.Add,
                    height = controlHeight,
                    compact = stackActions,
                    modifier = Modifier.testTag("subs-add"),
                    onClick = onAdd,
                )
            }
        }

        if (stackActions) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                titleBlock(Modifier.fillMaxWidth())
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    actionsBlock()
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                titleBlock(Modifier.weight(1f))
                actionsBlock()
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
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        if (hovered) scheme.primary.copy(alpha = 0.92f) else scheme.primary,
        colorTween(),
        label = "sub-add-bg",
    )
    Row(
        modifier
            .height(height)
            .pressMorph(interaction)
            .clip(PillShape)
            .background(bg)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (compact) 15.dp else 18.dp),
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
                HeaderPrimaryActionButton(
                    label = m.strings.get(R.string.subscriptions_add_link),
                    icon = Icons.Rounded.Add,
                    height = 48.dp,
                    compact = false,
                    modifier = Modifier.testTag("subs-empty-add"),
                    onClick = onAdd,
                )
                SquareToolbarButton(
                    icon = Icons.Rounded.QrCodeScanner,
                    contentDescription = m.strings.get(R.string.subscriptions_transfer_from_phone),
                    onClick = onPair,
                    modifier = Modifier.testTag("subs-empty-pair"),
                    label = m.strings.get(R.string.subscriptions_transfer_from_phone),
                    size = 48.dp,
                    tonal = true,
                )
            }
            if (manualServersCount > 0) {
                Text(
                    m.strings.get(R.string.subscriptions_manual_count, manualServersCount),
                    style = MonoStyle.copy(fontSize = 12.sp),
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

/* ── Calm M3E 2-Zone Segmented Subscription Card ──────────────────────────────────────────── */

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
    val hasProviderRouting = remember(sub.providerRouting) {
        sub.providerRouting?.profiles?.values?.any { !it.isEmpty } == true
    }
    val contentAlpha by animateFloatAsState(if (sub.enabled) 1f else 0.68f, colorTween(), label = "sub-content-alpha")

    var copied by remember(sub.id) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }

    val zoneCount = if (hasError) 3 else 2
    val topShape = connectedVerticalShape(index = 0, count = zoneCount, outer = 24.dp, inner = 6.dp)
    val bottomShape = connectedVerticalShape(index = zoneCount - 1, count = zoneCount, outer = 24.dp, inner = 6.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("sub-card-${sub.id}"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // Zone 0 (Top): Identity + Quota + Flat Metadata — zero nested boxes, zero positive status slop
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .glass(topShape, glassTint())
                .padding(
                    horizontal = if (compact) 16.dp else 20.dp,
                    vertical = if (compact) 14.dp else 16.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Identity row: Title + quiet inline host/paused subtitle left, M3 Switch right
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(
                    Modifier
                        .weight(1f)
                        .graphicsLayer { alpha = contentAlpha },
                    verticalArrangement = Arrangement.spacedBy(3.dp),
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
                    if (host != null || !sub.enabled) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (host != null) {
                                Text(
                                    host,
                                    Modifier
                                        .testTag("sub-host-${sub.id}")
                                        .weight(1f, fill = false),
                                    style = MonoStyle.copy(fontSize = 12.sp),
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (!sub.enabled) {
                                if (host != null) {
                                    Text(
                                        "·",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant.copy(alpha = 0.50f),
                                        maxLines = 1,
                                    )
                                }
                                Text(
                                    m.strings.get(R.string.subscriptions_status_paused),
                                    Modifier.testTag("sub-paused-${sub.id}"),
                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }

                Switch(
                    checked = sub.enabled,
                    onCheckedChange = { m.setSubscriptionEnabled(sub.id, it) },
                    modifier = Modifier.testTag("sub-toggle-${sub.id}"),
                )
            }

            // 2. Traffic & Expiry directly in top zone (flat, zero nested box, exception-only expiry badge)
            Column(
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = contentAlpha },
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (quota != null) {
                    val info = sub.userInfo!!
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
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
                                    style = MonoStyle.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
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
                                        "·",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant.copy(alpha = 0.50f),
                                        maxLines = 1,
                                    )
                                    Text(
                                        m.strings.get(R.string.subscriptions_quota_percent, pct),
                                        style = MonoStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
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
                                Icon(
                                    Icons.Rounded.AllInclusive,
                                    null,
                                    Modifier.size(16.dp),
                                    tint = scheme.onSurfaceVariant,
                                )
                                Text(
                                    m.strings.get(R.string.subscriptions_unlimited_traffic),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                    color = scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        if (quota.daysLeft != null) {
                            val expiryLabel = if (quota.isExpired) {
                                m.strings.get(R.string.subscriptions_expired)
                            } else {
                                m.strings.get(R.string.subscriptions_days_left, quota.daysLeft)
                            }
                            val isExpiringSoon = !quota.isExpired && quota.daysLeft <= 7L
                            if (quota.isExpired || isExpiringSoon) {
                                val (badgeBg, badgeFg) = if (quota.isExpired) {
                                    scheme.errorContainer.copy(alpha = if (light) 0.90f else 0.74f) to scheme.onErrorContainer
                                } else {
                                    semantic.latencyMedium.copy(alpha = if (light) 0.16f else 0.20f) to semantic.latencyMedium
                                }
                                Text(
                                    expiryLabel,
                                    Modifier
                                        .testTag("sub-expiry-${sub.id}")
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(badgeBg)
                                        .padding(horizontal = 7.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = badgeFg,
                                    maxLines = 1,
                                )
                            } else {
                                Text(
                                    expiryLabel,
                                    Modifier.testTag("sub-expiry-${sub.id}"),
                                    style = MonoStyle.copy(fontSize = 12.sp),
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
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
                            if (animatedFraction < 0.96f) {
                                Box(
                                    Modifier
                                        .align(Alignment.CenterEnd)
                                        .padding(end = 1.5.dp)
                                        .size(3.dp)
                                        .clip(CircleShape)
                                        .background(barColor.copy(alpha = 0.55f)),
                                )
                            }
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Icon(
                            Icons.Rounded.AllInclusive,
                            null,
                            Modifier.size(15.dp),
                            tint = scheme.onSurfaceVariant.copy(alpha = 0.78f),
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

            // 3. Flat typographic metadata line (zero boxes/pills around server count or provider routing)
            Row(
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = contentAlpha },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    m.strings.plural(R.plurals.servers, sub.nodeIds.size),
                    Modifier.testTag("sub-servers-${sub.id}"),
                    style = MonoStyle.copy(fontSize = 12.sp),
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Text(
                    "·",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant.copy(alpha = 0.50f),
                    maxLines = 1,
                )
                Text(
                    m.strings.get(R.string.subscriptions_updated_at, m.strings.relativeTime(sub.lastUpdatedEpochMillis)),
                    Modifier
                        .testTag("sub-updated-${sub.id}")
                        .weight(1f, fill = false),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (hasProviderRouting) {
                    Text(
                        "·",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.50f),
                        maxLines = 1,
                    )
                    Text(
                        m.strings.get(R.string.subscriptions_provider_routing_badge),
                        Modifier.testTag("sub-routing-${sub.id}"),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }

        // Optional Middle Zone (Error Strip — only shown on actual error)
        if (hasError) {
            val errorShape = connectedVerticalShape(index = 1, count = zoneCount, outer = 24.dp, inner = 6.dp)
            Row(
                Modifier
                    .fillMaxWidth()
                    .testTag("sub-error-${sub.id}")
                    .clip(errorShape)
                    .background(scheme.errorContainer.copy(alpha = if (light) 0.88f else 0.72f))
                    .padding(
                        horizontal = if (compact) 14.dp else 18.dp,
                        vertical = 10.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Rounded.CloudOff, null, Modifier.size(16.dp), tint = scheme.onErrorContainer)
                Text(
                    sub.lastError!!.takeIf { it.isNotBlank() }
                        ?: m.strings.get(R.string.subscriptions_refresh_failed_fallback),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onErrorContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                SubErrorRetryButton(
                    label = m.strings.get(R.string.action_retry),
                    enabled = !anyRefreshing,
                    modifier = Modifier.testTag("sub-retry-${sub.id}"),
                    onClick = onRefresh,
                )
            }
        }

        // Bottom Zone: Portal links left + M3E Connected Button Group (2dp gap, 16/4dp) right
        Row(
            Modifier
                .fillMaxWidth()
                .glass(bottomShape, glassTint(PageGlassAlpha))
                .padding(
                    horizontal = if (compact) 14.dp else 16.dp,
                    vertical = 10.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (sub.hasBillingAction) {
                    val urgentRenew = quota?.isExpired == true || hasError
                    SubPortalActionButton(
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
                    SubPortalActionButton(
                        label = m.strings.get(R.string.subscriptions_action_account),
                        icon = null,
                        accent = false,
                        prominent = false,
                        modifier = Modifier.testTag("sub-account-${sub.id}"),
                        onClick = { m.openSubscriptionPortal(sub.id) },
                    )
                }
                if (sub.supportUrl != null) {
                    SubPortalActionButton(
                        label = m.strings.get(R.string.subscriptions_action_support),
                        icon = null,
                        accent = false,
                        prominent = false,
                        modifier = Modifier.testTag("sub-support-${sub.id}"),
                        onClick = { m.openSubscriptionSupport(sub.id) },
                    )
                }
            }

            val hasCopy = sub.url.isNotBlank()
            val utilCount = if (hasCopy) 3 else 2
            val refreshShape = connectedSegmentShape(index = 0, count = utilCount, outer = 16.dp, inner = 4.dp)
            val refreshLabel = m.strings.get(R.string.subscriptions_refresh_one)

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                YumiTooltipArea(
                    text = refreshLabel,
                    position = TooltipPosition.AboveEndAligned,
                ) {
                    if (isRefreshingThis) {
                        Box(
                            Modifier
                                .height(34.dp)
                                .defaultMinSize(minWidth = 34.dp)
                                .testTag("sub-refresh-${sub.id}")
                                .semantics { contentDescription = refreshLabel }
                                .clip(refreshShape)
                                .background(scheme.onSurface.copy(alpha = if (light) 0.04f else 0.05f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            LoadingIndicator(Modifier.size(15.dp), color = scheme.primary)
                        }
                    } else {
                        ConnectedGroupButton(
                            label = null,
                            icon = Icons.Rounded.Refresh,
                            shape = refreshShape,
                            onClick = onRefresh,
                            modifier = Modifier.testTag("sub-refresh-${sub.id}"),
                            enabled = !anyRefreshing,
                            height = 34.dp,
                            contentDescription = refreshLabel,
                        )
                    }
                }

                if (hasCopy) {
                    val copyShape = connectedSegmentShape(index = 1, count = utilCount, outer = 16.dp, inner = 4.dp)
                    val copyLabel = m.strings.get(
                        if (copied) R.string.subscriptions_link_copied
                        else R.string.subscriptions_copy_link,
                    )
                    YumiTooltipArea(
                        text = copyLabel,
                        position = TooltipPosition.AboveEndAligned,
                    ) {
                        ConnectedGroupButton(
                            label = null,
                            icon = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                            shape = copyShape,
                            onClick = {
                                if (onCopyLink(sub.url)) copied = true
                            },
                            modifier = Modifier.testTag("sub-copy-${sub.id}"),
                            selected = copied,
                            height = 34.dp,
                            contentDescription = copyLabel,
                        )
                    }
                }

                val deleteShape = connectedSegmentShape(index = utilCount - 1, count = utilCount, outer = 16.dp, inner = 4.dp)
                val deleteLabel = m.strings.get(R.string.subscriptions_delete)
                YumiTooltipArea(
                    text = deleteLabel,
                    position = TooltipPosition.AboveEndAligned,
                ) {
                    ConnectedGroupButton(
                        label = null,
                        icon = Icons.Rounded.DeleteOutline,
                        shape = deleteShape,
                        onClick = onRemove,
                        modifier = Modifier.testTag("sub-delete-${sub.id}"),
                        destructive = true,
                        height = 34.dp,
                        contentDescription = deleteLabel,
                    )
                }
            }
        }
    }
}

@Composable
private fun SubErrorRetryButton(
    label: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        when {
            !enabled -> scheme.onErrorContainer.copy(alpha = 0.08f)
            hovered -> scheme.onErrorContainer.copy(alpha = 0.22f)
            else -> scheme.onErrorContainer.copy(alpha = 0.13f)
        },
        colorTween(),
        label = "sub-retry-bg",
    )
    Box(
        modifier
            .height(28.dp)
            .pressMorph(interaction, enabled)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .hoverable(interaction, enabled = enabled)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = if (enabled) scheme.onErrorContainer else scheme.onErrorContainer.copy(alpha = 0.50f),
            maxLines = 1,
        )
    }
}

@Composable
private fun SubPortalActionButton(
    label: String,
    icon: ImageVector?,
    accent: Boolean,
    prominent: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    val shape = if (accent) RoundedCornerShape(10.dp) else RoundedCornerShape(8.dp)
    val bg by animateColorAsState(
        when {
            accent && hovered -> scheme.primary.copy(alpha = 0.90f)
            accent -> scheme.primary
            prominent && hovered -> scheme.onSurface.copy(alpha = if (light) 0.12f else 0.14f)
            prominent -> scheme.onSurface.copy(alpha = if (light) 0.065f else 0.085f)
            hovered -> scheme.onSurface.copy(alpha = if (light) 0.07f else 0.10f)
            else -> Color.Transparent
        },
        colorTween(),
        label = "sub-portal-bg",
    )
    val fg by animateColorAsState(
        when {
            accent -> scheme.onPrimary
            prominent || hovered -> scheme.onSurface
            else -> scheme.onSurfaceVariant
        },
        colorTween(),
        label = "sub-portal-fg",
    )

    Row(
        modifier
            .height(32.dp)
            .pressMorph(interaction)
            .clip(shape)
            .background(bg)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (accent) 12.dp else if (prominent) 10.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(14.dp), tint = fg)
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
        )
    }
}
