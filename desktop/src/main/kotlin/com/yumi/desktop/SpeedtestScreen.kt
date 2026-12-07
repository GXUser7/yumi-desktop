package com.yumi.desktop

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mydrop.vpn.core.format.ValueAndUnit
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.SpeedPhase
import com.mydrop.vpn.core.model.SpeedTestState
import com.mydrop.vpn.data.Strings
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.ui.components.rememberEmojiText
import com.mydrop.vpn.ui.theme.DisplayFigures
import com.mydrop.vpn.ui.theme.LocalSemanticColors
import com.mydrop.vpn.ui.theme.MonoStyle
import com.mydrop.vpn.ui.theme.MyDropSemanticColors
import com.yumi.desktop.model.ServiceStatus
import kotlinx.coroutines.delay
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

/* ── Pure Speedtest helpers & non-linear dial math (unit-tested) ──────────────────────────── */

private const val SPEEDTEST_HOST = "speed.cloudflare.com"
private const val SPEEDTEST_STREAMS = 6

internal enum class SpeedDialFocus { Download, Upload }

internal data class SpeedScaleSpec(
    val ceilingMbps: Float,
    val stops: List<Float>,
    val topPlusLabel: Boolean = true,
)

internal object SpeedtestHelpers {
    private const val LOG_KNEE = 12f
    private val StandardStops = listOf(0f, 10f, 25f, 50f, 100f, 250f, 500f)
    private val GigabitStops = listOf(0f, 10f, 50f, 100f, 250f, 500f, 1000f)

    fun bytesToMbps(bytesPerSecond: Long): Float =
        if (bytesPerSecond <= 0L) 0f else bytesPerSecond * 8f / 1_000_000f

    fun scaleFor(peakMbps: Float): SpeedScaleSpec =
        if (peakMbps > 500f) SpeedScaleSpec(1000f, GigabitStops, topPlusLabel = true)
        else SpeedScaleSpec(500f, StandardStops, topPlusLabel = true)

    /**
     * Smooth logarithmic mapping onto 0..1 so 15 Mbps reads vividly (~22% sweep) while 600+ Mbps
     * dynamically expands onto the 1000+ Mbps ceiling without saturating early.
     */
    fun paceOfMbps(mbps: Float, ceilingMbps: Float): Float {
        if (mbps <= 0f || ceilingMbps <= 0f) return 0f
        return (ln(1f + mbps / LOG_KNEE) / ln(1f + ceilingMbps / LOG_KNEE)).coerceIn(0f, 1f)
    }

    fun paceOfBytes(bytesPerSecond: Long, ceilingMbps: Float): Float =
        paceOfMbps(bytesToMbps(bytesPerSecond), ceilingMbps)

    fun stopLabel(stop: Float, isTop: Boolean, topPlusLabel: Boolean): String = when {
        stop <= 0f -> "0"
        isTop && topPlusLabel -> "${stop.toInt()}+"
        else -> stop.toInt().toString()
    }

    fun peakDownloadBytes(state: SpeedTestState): Long = maxOf(
        state.downloadBytesPerSecond,
        state.downloadSeries.maxOrNull() ?: 0L,
        if (state.phase == SpeedPhase.Download) state.series.maxOrNull() ?: 0L else 0L,
        if (state.phase == SpeedPhase.Download) state.liveBytesPerSecond else 0L,
    )

    fun peakUploadBytes(state: SpeedTestState): Long = maxOf(
        state.uploadBytesPerSecond,
        state.uploadSeries.maxOrNull() ?: 0L,
        if (state.phase == SpeedPhase.Upload) state.series.maxOrNull() ?: 0L else 0L,
        if (state.phase == SpeedPhase.Upload) state.liveBytesPerSecond else 0L,
    )

    fun dialBytesPerSecond(state: SpeedTestState, focus: SpeedDialFocus): Long = when (state.phase) {
        SpeedPhase.Download, SpeedPhase.Upload -> state.liveBytesPerSecond
        SpeedPhase.Done -> when (focus) {
            SpeedDialFocus.Upload -> state.uploadBytesPerSecond.takeIf { it > 0L } ?: state.downloadBytesPerSecond
            SpeedDialFocus.Download -> state.downloadBytesPerSecond.takeIf { it > 0L } ?: state.uploadBytesPerSecond
        }
        SpeedPhase.Failed -> state.downloadBytesPerSecond
        SpeedPhase.Idle, SpeedPhase.Latency -> 0L
    }

    fun highestObservedMbps(state: SpeedTestState): Float {
        val peakBytes = maxOf(
            state.liveBytesPerSecond,
            peakDownloadBytes(state),
            peakUploadBytes(state),
        )
        return bytesToMbps(peakBytes)
    }

    fun latencyQualityRes(latencyMillis: Int): Int = when {
        latencyMillis < 60 -> R.string.speedtest_quality_fast
        latencyMillis < 160 -> R.string.speedtest_quality_good
        else -> R.string.speedtest_quality_slow
    }

    fun latencyQualityColor(latencyMillis: Int, semantic: MyDropSemanticColors): Color = when {
        latencyMillis < 60 -> semantic.latencyFast
        latencyMillis < 160 -> semantic.latencyMedium
        else -> semantic.latencySlow
    }

    fun phaseBadgeRes(phase: SpeedPhase): Int = when (phase) {
        SpeedPhase.Idle -> R.string.speedtest_phase_idle_badge
        SpeedPhase.Latency -> R.string.speedtest_phase_ping_badge
        SpeedPhase.Download -> R.string.speedtest_phase_download_badge
        SpeedPhase.Upload -> R.string.speedtest_phase_upload_badge
        SpeedPhase.Done -> R.string.speedtest_phase_done_badge
        SpeedPhase.Failed -> R.string.speedtest_phase_error_badge
    }

    fun measuredRouteLabel(strings: Strings, state: SpeedTestState): String = when {
        state.throughTunnel && !state.serverName.isNullOrBlank() ->
            strings.get(R.string.speed_through_server, state.serverName!!)
        state.throughTunnel -> strings.get(R.string.speed_through_tunnel)
        else -> strings.get(R.string.speedtest_context_route_direct)
    }

    fun formatSummary(strings: Strings, state: SpeedTestState): String {
        val route = measuredRouteLabel(strings, state)
        val down = strings.megabits(state.downloadBytesPerSecond).toString()
        val up = strings.megabits(state.uploadBytesPerSecond).toString()
        return strings.get(
            R.string.speedtest_summary_format,
            route,
            down,
            up,
            state.latencyMillis,
            state.jitterMillis,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
internal val SpeedTooltipBelow = tooltipPlacementFor(TooltipPosition.BelowCenter, gap = 8.dp)

@OptIn(ExperimentalFoundationApi::class)
internal val SpeedTooltipAbove = tooltipPlacementFor(TooltipPosition.AboveCenter, gap = 8.dp)

private fun copyToClipboard(text: String): Boolean = runCatching {
    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    true
}.getOrDefault(false)

/* ── Main Speedtest / Speedometer Screen ──────────────────────────────────────────────────── */

@Composable
internal fun SpeedtestScreen(
    m: DesktopModel,
    onCopyText: (String) -> Boolean = ::copyToClipboard,
) {
    val semantic = LocalSemanticColors.current
    val scheme = MaterialTheme.colorScheme
    val speed by m.speed.collectAsState()
    val status by m.collectUiStatus()
    val activeNode by m.activeNode.collectAsState()
    val profiles by m.profiles.state.collectAsState()
    val compact = LocalCompactLayout.current

    val isConnected = status.state == "connected"
    val isSwitching = status.state in listOf("connecting", "disconnecting")
    val connectedNode: ProxyNode? = remember(isConnected, activeNode, profiles.nodes, status.nodeId) {
        if (isConnected) activeNode ?: profiles.nodes.firstOrNull { it.id == status.nodeId } else null
    }
    val running = speed.running
    val controlsEnabled = !isSwitching

    var dialFocus by remember { mutableStateOf(SpeedDialFocus.Download) }
    LaunchedEffect(speed.phase) {
        when (speed.phase) {
            SpeedPhase.Download, SpeedPhase.Idle, SpeedPhase.Latency -> dialFocus = SpeedDialFocus.Download
            SpeedPhase.Upload -> dialFocus = SpeedDialFocus.Upload
            SpeedPhase.Done -> dialFocus = SpeedDialFocus.Download
            SpeedPhase.Failed -> Unit
        }
    }

    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(2200)
            copied = false
        }
    }
    LaunchedEffect(speed.phase, speed.downloadBytesPerSecond, speed.uploadBytesPerSecond) {
        copied = false
    }

    val effectiveFocus = when (speed.phase) {
        SpeedPhase.Upload -> SpeedDialFocus.Upload
        SpeedPhase.Download -> SpeedDialFocus.Download
        SpeedPhase.Done -> dialFocus
        else -> SpeedDialFocus.Download
    }

    val dialAccent = when (speed.phase) {
        SpeedPhase.Failed -> scheme.error
        SpeedPhase.Latency -> semantic.connecting
        SpeedPhase.Upload -> semantic.upload
        SpeedPhase.Done -> if (effectiveFocus == SpeedDialFocus.Upload) semantic.upload else semantic.download
        SpeedPhase.Download, SpeedPhase.Idle -> semantic.download
    }

    val routeUsesVpn = if (running) speed.throughTunnel else isConnected
    val headerServerName = if (running) speed.serverName else connectedNode?.name

    val peakDownBytes = remember(speed) { SpeedtestHelpers.peakDownloadBytes(speed) }
    val peakUpBytes = remember(speed) { SpeedtestHelpers.peakUploadBytes(speed) }
    val scale = remember(speed) { SpeedtestHelpers.scaleFor(SpeedtestHelpers.highestObservedMbps(speed)) }
    val dialBytes = remember(speed, effectiveFocus) { SpeedtestHelpers.dialBytesPerSecond(speed, effectiveFocus) }

    val onPrimaryAction = {
        if (running) m.cancelSpeed() else m.startSpeed()
    }
    val onCopyResult = {
        val summary = SpeedtestHelpers.formatSummary(m.strings, speed)
        if (onCopyText(summary)) copied = true
    }
    val onResetResult = {
        copied = false
        m.cancelSpeed()
    }

    BoxWithConstraints(Modifier.fillMaxSize().testTag("speedtest-screen")) {
        val wideTwoColumn = !compact && maxWidth >= 820.dp && maxHeight >= 560.dp

        when {
            wideTwoColumn -> {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SpeedtestHeaderIsland(
                        m = m,
                        speed = speed,
                        routeUsesVpn = routeUsesVpn,
                        serverName = headerServerName,
                        isSwitching = isSwitching,
                        controlsEnabled = controlsEnabled,
                        compact = false,
                        narrow = false,
                        onPrimaryAction = onPrimaryAction,
                    )
                    Row(
                        Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        HeroSpeedometerCard(
                            m = m,
                            speed = speed,
                            scale = scale,
                            dialBytes = dialBytes,
                            dialAccent = dialAccent,
                            focus = effectiveFocus,
                            routeUsesVpn = routeUsesVpn,
                            horizontal = false,
                            compact = false,
                            modifier = Modifier.weight(1.16f).fillMaxHeight(),
                        )
                        Column(
                            Modifier.weight(0.84f).fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            PingMetricCard(
                                m = m,
                                speed = speed,
                                compact = false,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            ThroughputMetricCard(
                                m = m,
                                title = m.strings.get(R.string.speedtest_metric_download),
                                icon = Icons.Rounded.ArrowDownward,
                                accent = semantic.download,
                                valueBytes = if (speed.phase == SpeedPhase.Download) speed.liveBytesPerSecond else speed.downloadBytesPerSecond,
                                peakBytes = peakDownBytes,
                                samples = if (speed.phase == SpeedPhase.Download) speed.series else speed.downloadSeries,
                                isLive = speed.phase == SpeedPhase.Download,
                                isFocused = speed.phase == SpeedPhase.Done && effectiveFocus == SpeedDialFocus.Download,
                                clickable = speed.phase == SpeedPhase.Done && speed.downloadBytesPerSecond > 0L,
                                compact = false,
                                showSparkline = true,
                                testTagName = "speed-card-download",
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                onClick = { dialFocus = SpeedDialFocus.Download },
                            )
                            ThroughputMetricCard(
                                m = m,
                                title = m.strings.get(R.string.speedtest_metric_upload),
                                icon = Icons.Rounded.ArrowUpward,
                                accent = semantic.upload,
                                valueBytes = if (speed.phase == SpeedPhase.Upload) speed.liveBytesPerSecond else speed.uploadBytesPerSecond,
                                peakBytes = peakUpBytes,
                                samples = if (speed.phase == SpeedPhase.Upload) speed.series else speed.uploadSeries,
                                isLive = speed.phase == SpeedPhase.Upload,
                                isFocused = speed.phase == SpeedPhase.Done && effectiveFocus == SpeedDialFocus.Upload,
                                clickable = speed.phase == SpeedPhase.Done && speed.uploadBytesPerSecond > 0L,
                                compact = false,
                                showSparkline = true,
                                testTagName = "speed-card-upload",
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                onClick = { dialFocus = SpeedDialFocus.Upload },
                            )
                            ContextOrErrorCard(
                                m = m,
                                speed = speed,
                                isConnected = isConnected,
                                connectedNode = connectedNode,
                                copied = copied,
                                compact = false,
                                wideRow = false,
                                controlsEnabled = controlsEnabled,
                                onCopy = onCopyResult,
                                onReset = onResetResult,
                                onRetry = { m.startSpeed() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            !compact -> {
                // Narrow desktop layout (e.g. 860x720): fits cleanly in one viewport with scroll fallback.
                val scroll = rememberScrollState()
                val needsScroll = maxHeight < 630.dp
                Box(Modifier.fillMaxSize()) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .then(if (needsScroll) Modifier.verticalScroll(scroll).padding(end = 12.dp, bottom = 8.dp) else Modifier),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SpeedtestHeaderIsland(
                            m = m,
                            speed = speed,
                            routeUsesVpn = routeUsesVpn,
                            serverName = headerServerName,
                            isSwitching = isSwitching,
                            controlsEnabled = controlsEnabled,
                            compact = false,
                            narrow = true,
                            onPrimaryAction = onPrimaryAction,
                        )
                        HeroSpeedometerCard(
                            m = m,
                            speed = speed,
                            scale = scale,
                            dialBytes = dialBytes,
                            dialAccent = dialAccent,
                            focus = effectiveFocus,
                            routeUsesVpn = routeUsesVpn,
                            horizontal = true,
                            compact = false,
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (needsScroll) Modifier.height(276.dp) else Modifier.weight(1f).heightIn(min = 248.dp)),
                        )
                        Row(
                            Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            PingMetricCard(
                                m = m,
                                speed = speed,
                                compact = true,
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                            ThroughputMetricCard(
                                m = m,
                                title = m.strings.get(R.string.speedtest_metric_download),
                                icon = Icons.Rounded.ArrowDownward,
                                accent = semantic.download,
                                valueBytes = if (speed.phase == SpeedPhase.Download) speed.liveBytesPerSecond else speed.downloadBytesPerSecond,
                                peakBytes = peakDownBytes,
                                samples = if (speed.phase == SpeedPhase.Download) speed.series else speed.downloadSeries,
                                isLive = speed.phase == SpeedPhase.Download,
                                isFocused = speed.phase == SpeedPhase.Done && effectiveFocus == SpeedDialFocus.Download,
                                clickable = speed.phase == SpeedPhase.Done && speed.downloadBytesPerSecond > 0L,
                                compact = true,
                                showSparkline = false,
                                testTagName = "speed-card-download",
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                onClick = { dialFocus = SpeedDialFocus.Download },
                            )
                            ThroughputMetricCard(
                                m = m,
                                title = m.strings.get(R.string.speedtest_metric_upload),
                                icon = Icons.Rounded.ArrowUpward,
                                accent = semantic.upload,
                                valueBytes = if (speed.phase == SpeedPhase.Upload) speed.liveBytesPerSecond else speed.uploadBytesPerSecond,
                                peakBytes = peakUpBytes,
                                samples = if (speed.phase == SpeedPhase.Upload) speed.series else speed.uploadSeries,
                                isLive = speed.phase == SpeedPhase.Upload,
                                isFocused = speed.phase == SpeedPhase.Done && effectiveFocus == SpeedDialFocus.Upload,
                                clickable = speed.phase == SpeedPhase.Done && speed.uploadBytesPerSecond > 0L,
                                compact = true,
                                showSparkline = false,
                                testTagName = "speed-card-upload",
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                onClick = { dialFocus = SpeedDialFocus.Upload },
                            )
                        }
                        ContextOrErrorCard(
                            m = m,
                            speed = speed,
                            isConnected = isConnected,
                            connectedNode = connectedNode,
                            copied = copied,
                            compact = false,
                            wideRow = true,
                            controlsEnabled = controlsEnabled,
                            onCopy = onCopyResult,
                            onReset = onResetResult,
                            onRetry = { m.startSpeed() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (needsScroll) {
                        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    }
                }
            }

            else -> {
                // Compact layout (e.g. 680x600): fits cleanly above the fold with scroll fallback.
                val scroll = rememberScrollState()
                val needsScroll = maxHeight < 556.dp
                Box(Modifier.fillMaxSize()) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(scroll)
                            .padding(end = if (needsScroll) 10.dp else 0.dp, bottom = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SpeedtestHeaderIsland(
                            m = m,
                            speed = speed,
                            routeUsesVpn = routeUsesVpn,
                            serverName = headerServerName,
                            isSwitching = isSwitching,
                            controlsEnabled = controlsEnabled,
                            compact = true,
                            narrow = true,
                            onPrimaryAction = onPrimaryAction,
                        )
                        HeroSpeedometerCard(
                            m = m,
                            speed = speed,
                            scale = scale,
                            dialBytes = dialBytes,
                            dialAccent = dialAccent,
                            focus = effectiveFocus,
                            routeUsesVpn = routeUsesVpn,
                            horizontal = true,
                            compact = true,
                            modifier = Modifier.fillMaxWidth().height(194.dp),
                        )
                        Row(
                            Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ThroughputMetricCard(
                                m = m,
                                title = m.strings.get(R.string.speedtest_metric_download),
                                icon = Icons.Rounded.ArrowDownward,
                                accent = semantic.download,
                                valueBytes = if (speed.phase == SpeedPhase.Download) speed.liveBytesPerSecond else speed.downloadBytesPerSecond,
                                peakBytes = peakDownBytes,
                                samples = if (speed.phase == SpeedPhase.Download) speed.series else speed.downloadSeries,
                                isLive = speed.phase == SpeedPhase.Download,
                                isFocused = speed.phase == SpeedPhase.Done && effectiveFocus == SpeedDialFocus.Download,
                                clickable = speed.phase == SpeedPhase.Done && speed.downloadBytesPerSecond > 0L,
                                compact = true,
                                showSparkline = false,
                                testTagName = "speed-card-download",
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                onClick = { dialFocus = SpeedDialFocus.Download },
                            )
                            ThroughputMetricCard(
                                m = m,
                                title = m.strings.get(R.string.speedtest_metric_upload),
                                icon = Icons.Rounded.ArrowUpward,
                                accent = semantic.upload,
                                valueBytes = if (speed.phase == SpeedPhase.Upload) speed.liveBytesPerSecond else speed.uploadBytesPerSecond,
                                peakBytes = peakUpBytes,
                                samples = if (speed.phase == SpeedPhase.Upload) speed.series else speed.uploadSeries,
                                isLive = speed.phase == SpeedPhase.Upload,
                                isFocused = speed.phase == SpeedPhase.Done && effectiveFocus == SpeedDialFocus.Upload,
                                clickable = speed.phase == SpeedPhase.Done && speed.uploadBytesPerSecond > 0L,
                                compact = true,
                                showSparkline = false,
                                testTagName = "speed-card-upload",
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                onClick = { dialFocus = SpeedDialFocus.Upload },
                            )
                        }
                        PingMetricCard(
                            m = m,
                            speed = speed,
                            compact = true,
                            inlineRow = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        ContextOrErrorCard(
                            m = m,
                            speed = speed,
                            isConnected = isConnected,
                            connectedNode = connectedNode,
                            copied = copied,
                            compact = true,
                            wideRow = true,
                            controlsEnabled = controlsEnabled,
                            onCopy = onCopyResult,
                            onReset = onResetResult,
                            onRetry = { m.startSpeed() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (needsScroll) {
                        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    }
                }
            }
        }
    }
}

/* ── Compact Header Island ────────────────────────────────────────────────────────────────── */

@Composable
private fun SpeedtestHeaderIsland(
    m: DesktopModel,
    speed: SpeedTestState,
    routeUsesVpn: Boolean,
    serverName: String?,
    isSwitching: Boolean,
    controlsEnabled: Boolean,
    compact: Boolean,
    narrow: Boolean,
    onPrimaryAction: () -> Unit,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme
    val kicker = s.get(if (routeUsesVpn) R.string.speedtest_kicker_vpn else R.string.speedtest_kicker_direct)
    val titleStyle = when {
        compact -> MaterialTheme.typography.displaySmall.copy(fontSize = 22.sp, lineHeight = 26.sp)
        narrow -> MaterialTheme.typography.displaySmall.copy(fontSize = 25.sp, lineHeight = 30.sp)
        else -> MaterialTheme.typography.displaySmall.copy(fontSize = 28.sp, lineHeight = 34.sp)
    }

    val headerPadding = if (compact) {
        PaddingValues(horizontal = 14.dp, vertical = 10.dp)
    } else {
        PaddingValues(horizontal = 22.dp, vertical = 16.dp)
    }

    Box(
        Modifier
            .fillMaxWidth()
            .testTag("page-header")
            .glass(PanelShape, glassTint())
            .padding(headerPadding),
    ) {
        if (compact) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Kicker(kicker, color = if (routeUsesVpn) scheme.primary else scheme.onSurfaceVariant)
                        Text(
                            s.get(R.string.speedtest_title),
                            Modifier.testTag("page-title"),
                            style = titleStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    SpeedActionButton(
                        m = m,
                        speed = speed,
                        enabled = controlsEnabled,
                        height = 38.dp,
                        onClick = onPrimaryAction,
                    )
                }
                SpeedPathReadout(
                    m = m,
                    routeUsesVpn = routeUsesVpn,
                    serverName = serverName,
                    isSwitching = isSwitching,
                    maxWidth = 520.dp,
                )
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Kicker(kicker, color = if (routeUsesVpn) scheme.primary else scheme.onSurfaceVariant)
                    Text(
                        s.get(R.string.speedtest_title),
                        Modifier.testTag("page-title"),
                        style = titleStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                SpeedPathReadout(
                    m = m,
                    routeUsesVpn = routeUsesVpn,
                    serverName = serverName,
                    isSwitching = isSwitching,
                    maxWidth = if (narrow) 320.dp else 460.dp,
                )
                SpeedActionButton(
                    m = m,
                    speed = speed,
                    enabled = controlsEnabled,
                    height = 46.dp,
                    onClick = onPrimaryAction,
                )
            }
        }
    }
}

@Composable
private fun SpeedPathReadout(
    m: DesktopModel,
    routeUsesVpn: Boolean,
    serverName: String?,
    isSwitching: Boolean,
    maxWidth: Dp,
    modifier: Modifier = Modifier,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val tooltipText = s.get(
        if (routeUsesVpn) R.string.speedtest_path_pill_tooltip_vpn
        else R.string.speedtest_path_pill_tooltip_direct,
    )

    YumiTooltipArea(
        text = tooltipText,
        position = TooltipPosition.BelowCenter,
        gap = 8.dp,
    ) {
        Row(
            modifier
                .testTag("speed-path-pill")
                .semantics(mergeDescendants = true) {}
                .widthIn(max = maxWidth),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            when {
                isSwitching -> {
                    LoadingIndicator(Modifier.size(14.dp), color = semantic.connecting)
                    Text(
                        text = s.get(R.string.speedtest_path_switching),
                        style = MaterialTheme.typography.labelLarge,
                        color = semantic.connecting,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                routeUsesVpn && !serverName.isNullOrBlank() -> {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = scheme.onSurfaceVariant,
                    )
                    Text(
                        text = "${s.get(R.string.speedtest_path_vpn_prefix)} ·",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    Text(
                        text = rememberEmojiText(serverName, 13.5.sp),
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                routeUsesVpn -> {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = scheme.onSurfaceVariant,
                    )
                    Text(
                        text = s.get(R.string.speed_through_tunnel),
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                else -> {
                    Icon(
                        imageVector = Icons.Rounded.Public,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = scheme.onSurfaceVariant,
                    )
                    Text(
                        text = s.get(R.string.speedtest_path_direct),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeedActionButton(
    m: DesktopModel,
    speed: SpeedTestState,
    enabled: Boolean,
    height: Dp,
    onClick: () -> Unit,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val running = speed.running

    val bg by animateColorAsState(
        when {
            !enabled -> scheme.onSurface.copy(alpha = 0.08f)
            running -> if (hovered) scheme.errorContainer else scheme.errorContainer.copy(alpha = 0.86f)
            else -> if (hovered) scheme.primary.copy(alpha = 0.90f) else scheme.primary
        },
        colorTween(),
        label = "speed-action-bg",
    )
    val fg by animateColorAsState(
        when {
            !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.5f)
            running -> scheme.onErrorContainer
            else -> scheme.onPrimary
        },
        colorTween(),
        label = "speed-action-fg",
    )
    val icon = when {
        running -> Icons.Rounded.Stop
        speed.phase == SpeedPhase.Failed -> Icons.Rounded.Refresh
        speed.hasResult -> Icons.Rounded.Refresh
        else -> Icons.Rounded.PlayArrow
    }
    val text = s.get(
        when {
            running -> R.string.speed_stop
            speed.phase == SpeedPhase.Failed -> R.string.action_retry
            speed.hasResult -> R.string.speed_again
            else -> R.string.speed_start
        },
    )

    Row(
        Modifier
            .height(height)
            .testTag("speed-action-button")
            .pressMorph(interaction, enabled)
            .clip(PillShape)
            .background(bg)
            .hoverable(interaction)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, Modifier.size(19.dp), tint = fg)
        Text(text, style = MaterialTheme.typography.labelLarge, color = fg, maxLines = 1)
    }
}

/* ── Hero Speedometer Dial Card ───────────────────────────────────────────────────────────── */

@Composable
private fun HeroSpeedometerCard(
    m: DesktopModel,
    speed: SpeedTestState,
    scale: SpeedScaleSpec,
    dialBytes: Long,
    dialAccent: Color,
    focus: SpeedDialFocus,
    routeUsesVpn: Boolean,
    horizontal: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current

    GlassPanel(
        modifier = modifier.testTag("speed-hero-card"),
        shape = PanelShape,
        padding = PaddingValues(if (compact) 14.dp else 20.dp),
        spacing = if (compact) 10.dp else 14.dp,
    ) {
        if (horizontal) {
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BoxWithConstraints(
                    Modifier
                        .fillMaxHeight()
                        .aspectRatio(1f, matchHeightConstraintsFirst = true)
                        .testTag("speed-dial-box"),
                    contentAlignment = Alignment.Center,
                ) {
                    val side = minOf(maxWidth, maxHeight)
                    SpeedometerDialWithReadout(
                        m = m,
                        speed = speed,
                        scale = scale,
                        dialBytes = dialBytes,
                        accent = dialAccent,
                        focus = focus,
                        side = side,
                        compact = compact,
                    )
                }
                Column(
                    Modifier.weight(1f).fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    PhasePipelineHeader(m, speed, dialAccent, compact = compact)
                    Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
                    SpeedWaveformPanel(
                        m = m,
                        speed = speed,
                        accent = dialAccent,
                        focus = focus,
                        routeUsesVpn = routeUsesVpn,
                        compact = compact,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
        } else {
            PhasePipelineHeader(m, speed, dialAccent, compact = false)
            BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().testTag("speed-dial-box"),
                contentAlignment = Alignment.Center,
            ) {
                val side = minOf(maxWidth, maxHeight).coerceIn(200.dp, 360.dp)
                SpeedometerDialWithReadout(
                    m = m,
                    speed = speed,
                    scale = scale,
                    dialBytes = dialBytes,
                    accent = dialAccent,
                    focus = focus,
                    side = side,
                    compact = false,
                )
            }
            SpeedWaveformPanel(
                m = m,
                speed = speed,
                accent = dialAccent,
                focus = focus,
                routeUsesVpn = routeUsesVpn,
                compact = false,
                modifier = Modifier.fillMaxWidth().height(114.dp),
            )
        }
    }
}

@Composable
private fun PhasePipelineHeader(
    m: DesktopModel,
    speed: SpeedTestState,
    accent: Color,
    compact: Boolean,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (compact) 0.dp else 10.dp)) {
        Row(
            Modifier.fillMaxWidth().testTag("speed-phase-header"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (compact) {
                PhaseStatusBadge(m, speed.phase)
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PhaseStepItem(
                        stepNumber = "1",
                        label = s.get(R.string.speedtest_phase_ping_badge),
                        state = when (speed.phase) {
                            SpeedPhase.Latency -> StepState.Active
                            SpeedPhase.Download, SpeedPhase.Upload, SpeedPhase.Done -> StepState.Done
                            SpeedPhase.Failed -> if (speed.latencyMillis > 0) StepState.Done else StepState.Error
                            SpeedPhase.Idle -> StepState.Pending
                        },
                        activeColor = semantic.connecting,
                        activeContentColor = scheme.onSecondary,
                    )
                    Text(
                        "→",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.45f),
                    )
                    PhaseStepItem(
                        stepNumber = "2",
                        label = s.get(R.string.speedtest_phase_download_badge),
                        state = when (speed.phase) {
                            SpeedPhase.Download -> StepState.Active
                            SpeedPhase.Upload, SpeedPhase.Done -> StepState.Done
                            SpeedPhase.Failed -> if (speed.downloadBytesPerSecond > 0) StepState.Done else StepState.Pending
                            else -> StepState.Pending
                        },
                        activeColor = semantic.download,
                        activeContentColor = scheme.onPrimary,
                    )
                    Text(
                        "→",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.45f),
                    )
                    PhaseStepItem(
                        stepNumber = "3",
                        label = s.get(R.string.speedtest_phase_upload_badge),
                        state = when (speed.phase) {
                            SpeedPhase.Upload -> StepState.Active
                            SpeedPhase.Done -> StepState.Done
                            SpeedPhase.Failed -> if (speed.downloadBytesPerSecond > 0) StepState.Error else StepState.Pending
                            else -> StepState.Pending
                        },
                        activeColor = semantic.upload,
                        activeContentColor = scheme.onTertiary,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            when (speed.phase) {
                SpeedPhase.Download, SpeedPhase.Upload -> {
                    Text(
                        "${(speed.phaseProgress.coerceIn(0f, 1f) * 100f).roundToInt()}%",
                        Modifier.testTag("speed-phase-status"),
                        style = MonoStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = accent,
                        maxLines = 1,
                    )
                }
                SpeedPhase.Latency -> if (!compact) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        LoadingIndicator(Modifier.size(13.dp), color = semantic.connecting)
                        Text(
                            s.get(R.string.speedtest_phase_ping_badge),
                            Modifier.testTag("speed-phase-status"),
                            style = MonoStyle.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = semantic.connecting,
                            maxLines = 1,
                        )
                    }
                }
                SpeedPhase.Done -> {
                    val peak = maxOf(SpeedtestHelpers.peakDownloadBytes(speed), SpeedtestHelpers.peakUploadBytes(speed))
                    val doneReadout = if (peak > 0L) {
                        s.get(R.string.speedtest_peak_value, s.megabits(peak).toString())
                    } else {
                        s.get(R.string.speed_phase_done)
                    }
                    Text(
                        doneReadout,
                        Modifier.testTag("speed-phase-status"),
                        style = MonoStyle.copy(fontSize = 11.5.sp),
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                SpeedPhase.Failed -> if (!compact) {
                    Row(
                        Modifier
                            .testTag("speed-phase-status")
                            .clip(RoundedCornerShape(8.dp))
                            .background(scheme.errorContainer.copy(alpha = 0.78f))
                            .padding(horizontal = 9.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(13.dp), tint = scheme.onErrorContainer)
                        Text(
                            s.get(R.string.speedtest_phase_error_badge),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = scheme.onErrorContainer,
                            maxLines = 1,
                        )
                    }
                }
                SpeedPhase.Idle -> {
                    Text(
                        s.get(R.string.speedtest_context_streams_value, SPEEDTEST_STREAMS),
                        Modifier.testTag("speed-phase-status"),
                        style = MonoStyle.copy(fontSize = 11.5.sp),
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
        if (!compact) {
            HorizontalDivider(color = scheme.onSurface.copy(alpha = 0.09f))
        }
    }
}

private enum class StepState { Pending, Active, Done, Error }

@Composable
private fun PhaseStepItem(
    stepNumber: String,
    label: String,
    state: StepState,
    activeColor: Color,
    activeContentColor: Color,
) {
    val scheme = MaterialTheme.colorScheme
    val badgeBg by animateColorAsState(
        when (state) {
            StepState.Active -> activeColor
            StepState.Done -> scheme.primaryContainer
            StepState.Error -> scheme.errorContainer
            StepState.Pending -> scheme.onSurface.copy(alpha = 0.07f)
        },
        colorTween(),
        label = "step-badge-bg",
    )
    val badgeFg by animateColorAsState(
        when (state) {
            StepState.Active -> activeContentColor
            StepState.Done -> scheme.onPrimaryContainer
            StepState.Error -> scheme.onErrorContainer
            StepState.Pending -> scheme.onSurfaceVariant
        },
        colorTween(),
        label = "step-badge-fg",
    )
    val labelFg by animateColorAsState(
        when (state) {
            StepState.Active -> activeColor
            StepState.Done -> scheme.onSurface
            StepState.Error -> scheme.error
            StepState.Pending -> scheme.onSurfaceVariant
        },
        colorTween(),
        label = "step-label-fg",
    )
    Column(
        modifier = Modifier.width(IntrinsicSize.Max),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                Modifier
                    .size(20.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(badgeBg),
                contentAlignment = Alignment.Center,
            ) {
                when (state) {
                    StepState.Done -> Icon(Icons.Rounded.Check, null, Modifier.size(12.dp), tint = badgeFg)
                    StepState.Error -> Icon(Icons.Rounded.PriorityHigh, null, Modifier.size(12.dp), tint = badgeFg)
                    else -> Text(
                        stepNumber,
                        style = MonoStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                        color = badgeFg,
                        maxLines = 1,
                    )
                }
            }
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (state == StepState.Active) FontWeight.Bold else FontWeight.SemiBold,
                ),
                color = labelFg,
                maxLines = 1,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(2.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(if (state == StepState.Active) activeColor else Color.Transparent),
        )
    }
}

@Composable
private fun PhaseStatusBadge(m: DesktopModel, phase: SpeedPhase) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    // Exception-Based UI: stay silent on Idle and Done (never render "• Готов" or "• Готово").
    when (phase) {
        SpeedPhase.Idle, SpeedPhase.Done -> Unit
        SpeedPhase.Latency, SpeedPhase.Download, SpeedPhase.Upload -> {
            val activeAccent = when (phase) {
                SpeedPhase.Latency -> semantic.connecting
                SpeedPhase.Download -> semantic.download
                else -> semantic.upload
            }
            Row(
                Modifier.testTag("speed-phase-badge"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LoadingIndicator(Modifier.size(13.dp), color = activeAccent)
                Text(
                    m.strings.get(SpeedtestHelpers.phaseBadgeRes(phase)),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = activeAccent,
                    maxLines = 1,
                )
            }
        }
        SpeedPhase.Failed -> {
            Row(
                Modifier
                    .testTag("speed-phase-badge")
                    .clip(RoundedCornerShape(8.dp))
                    .background(scheme.errorContainer.copy(alpha = 0.82f))
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(13.dp), tint = scheme.onErrorContainer)
                Text(
                    m.strings.get(R.string.speedtest_phase_error_badge),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = scheme.onErrorContainer,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun SpeedometerDialWithReadout(
    m: DesktopModel,
    speed: SpeedTestState,
    scale: SpeedScaleSpec,
    dialBytes: Long,
    accent: Color,
    focus: SpeedDialFocus,
    side: Dp,
    compact: Boolean,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val animatedAccent by animateColorAsState(accent, colorTween(), label = "dial-accent")

    Box(Modifier.size(side), contentAlignment = Alignment.Center) {
        SpeedometerDialCanvas(
            bytesPerSecond = dialBytes,
            scale = scale,
            phase = speed.phase,
            accent = animatedAccent,
            trackColor = scheme.onSurface.copy(alpha = if (light) 0.10f else 0.11f),
            innerPlateColor = scheme.onSurface.copy(alpha = if (light) 0.032f else 0.042f),
            hubCoreColor = if (light) scheme.surfaceContainerLowest else scheme.surfaceContainer,
            labelColor = scheme.onSurfaceVariant,
            activeLabelColor = scheme.onSurface,
            light = light,
            compact = compact || side < 220.dp,
            modifier = Modifier.fillMaxSize().testTag("speed-dial-canvas"),
        )

        val readoutSize = when {
            side >= 290.dp -> 40.sp
            side >= 235.dp -> 32.sp
            side >= 195.dp -> 26.sp
            else -> 22.sp
        }
        val readoutLine = when {
            side >= 290.dp -> 44.sp
            side >= 235.dp -> 36.sp
            side >= 195.dp -> 30.sp
            else -> 26.sp
        }
        val unitStyle = if (side >= 235.dp) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelSmall

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = if (side >= 240.dp) 10.dp else 4.dp)
                .widthIn(max = side * 0.78f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            when (speed.phase) {
                SpeedPhase.Idle -> {
                    Text(
                        "0",
                        Modifier.testTag("speed-readout-value"),
                        style = DisplayFigures.copy(fontSize = readoutSize, lineHeight = readoutLine),
                        color = scheme.onSurface.copy(alpha = 0.55f),
                        maxLines = 1,
                    )
                    Text(
                        s.get(R.string.unit_megabits_per_second),
                        style = unitStyle,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                SpeedPhase.Latency -> {
                    val valueText = if (speed.latencyMillis > 0) speed.latencyMillis.toString() else "…"
                    Text(
                        valueText,
                        Modifier.testTag("speed-readout-value"),
                        style = DisplayFigures.copy(fontSize = readoutSize, lineHeight = readoutLine),
                        color = animatedAccent,
                        maxLines = 1,
                    )
                    Text(
                        if (speed.latencyMillis > 0) s.get(R.string.unit_millis) else s.get(R.string.speedtest_phase_ping_badge),
                        style = unitStyle,
                        color = animatedAccent,
                        maxLines = 1,
                    )
                }
                SpeedPhase.Download, SpeedPhase.Upload -> {
                    val reading = s.megabits(dialBytes)
                    Text(
                        reading.value,
                        Modifier.testTag("speed-readout-value"),
                        style = DisplayFigures.copy(fontSize = readoutSize, lineHeight = readoutLine),
                        color = scheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        reading.unit,
                        style = unitStyle,
                        color = animatedAccent,
                        maxLines = 1,
                    )
                    if (side >= 225.dp) {
                        Text(
                            s.get(if (speed.phase == SpeedPhase.Upload) R.string.speedtest_phase_upload_badge else R.string.speedtest_phase_download_badge),
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                SpeedPhase.Done -> {
                    val reading = s.megabits(dialBytes)
                    Text(
                        reading.value,
                        Modifier.testTag("speed-readout-value"),
                        style = DisplayFigures.copy(fontSize = readoutSize, lineHeight = readoutLine),
                        color = scheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        reading.unit,
                        style = unitStyle,
                        color = animatedAccent,
                        maxLines = 1,
                    )
                    if (side >= 225.dp) {
                        val focusLabel = s.get(
                            if (focus == SpeedDialFocus.Upload) R.string.speedtest_metric_upload
                            else R.string.speedtest_metric_download,
                        )
                        Text(
                            "$focusLabel · ${s.get(R.string.speedtest_avg_label)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                SpeedPhase.Failed -> {
                    if (dialBytes > 0L) {
                        val reading = s.megabits(dialBytes)
                        Text(
                            reading.value,
                            Modifier.testTag("speed-readout-value"),
                            style = DisplayFigures.copy(fontSize = readoutSize, lineHeight = readoutLine),
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    } else {
                        Text(
                            "—",
                            Modifier.testTag("speed-readout-value"),
                            style = DisplayFigures.copy(fontSize = readoutSize, lineHeight = readoutLine),
                            color = scheme.error,
                            maxLines = 1,
                        )
                    }
                    Text(
                        s.get(R.string.speedtest_phase_error_badge),
                        style = unitStyle,
                        color = scheme.error,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private const val DIAL_START_DEGREES = 145f
private const val DIAL_SWEEP_DEGREES = 250f

@Composable
private fun SpeedometerDialCanvas(
    bytesPerSecond: Long,
    scale: SpeedScaleSpec,
    phase: SpeedPhase,
    accent: Color,
    trackColor: Color,
    innerPlateColor: Color,
    hubCoreColor: Color,
    labelColor: Color,
    activeLabelColor: Color,
    light: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val targetPace = SpeedtestHelpers.paceOfBytes(bytesPerSecond, scale.ceilingMbps)
    val animationsActive = LocalAnimationsActive.current
    val animatedPace by animateFloatAsState(
        targetValue = targetPace,
        animationSpec = spring(dampingRatio = 0.80f, stiffness = 240f),
        label = "speedometer-pace",
    )
    val pace = if (animationsActive) animatedPace else targetPace

    val latencyPulse = if (phase == SpeedPhase.Latency && animationsActive) {
        val infinite = rememberInfiniteTransition(label = "latency-pulse")
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(1400, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "latency-sweep",
        ).value
    } else if (phase == SpeedPhase.Latency) {
        0.42f
    } else {
        0f
    }

    val measurer = rememberTextMeasurer()
    val labelStyle = MonoStyle.copy(
        fontSize = if (compact) 9.sp else 10.5.sp,
        fontWeight = FontWeight.SemiBold,
    )
    val needlePath = remember { Path() }

    Canvas(modifier) {
        val dialCenter = Offset(size.width / 2f, size.height * 0.49f)
        val radius = minOf(size.width * 0.485f, size.height * 0.47f)
        if (radius <= 8f) return@Canvas

        val fill = pace.coerceIn(0f, 1f)
        val thickness = (radius * 0.086f).coerceAtLeast(if (compact) 4.5.dp.toPx() else 5.5.dp.toPx())
        // Keep numeric stops outside the arc so the needle never covers "0" or any other label.
        val arcRadius = radius * if (compact) 0.72f else 0.77f
        val arcTopLeft = Offset(dialCenter.x - arcRadius, dialCenter.y - arcRadius)
        val arcSize = Size(arcRadius * 2f, arcRadius * 2f)

        // 1. Ambient radial glass glow behind the dial.
        val isRunningPhase = phase == SpeedPhase.Latency || phase == SpeedPhase.Download || phase == SpeedPhase.Upload
        val glowAlpha = when {
            phase == SpeedPhase.Failed -> if (light) 0.11f else 0.15f
            isRunningPhase -> if (light) 0.12f else 0.18f
            fill > 0.01f -> if (light) 0.09f else 0.13f
            else -> if (light) 0.05f else 0.07f
        }
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(accent.copy(alpha = glowAlpha), accent.copy(alpha = glowAlpha * 0.35f), Color.Transparent),
                center = dialCenter,
                radius = arcRadius * 1.12f,
            ),
            radius = arcRadius * 1.12f,
            center = dialCenter,
        )

        // 2. Subtle matte inner dial disc (borderless glass depth).
        drawCircle(
            color = innerPlateColor,
            radius = arcRadius - thickness * 0.95f,
            center = dialCenter,
        )

        // 3. Base track arc.
        drawArc(
            color = trackColor,
            startAngle = DIAL_START_DEGREES,
            sweepAngle = DIAL_SWEEP_DEGREES,
            useCenter = false,
            topLeft = arcTopLeft,
            size = arcSize,
            style = Stroke(width = thickness, cap = StrokeCap.Round),
        )

        // 4. Latency radar sweep or active speed arc with properly rotated sweepGradient (zero seam).
        if (phase == SpeedPhase.Latency) {
            val pulseSpan = 48f
            val pulseStart = DIAL_START_DEGREES + (DIAL_SWEEP_DEGREES - pulseSpan) * latencyPulse
            drawArc(
                color = accent.copy(alpha = 0.20f),
                startAngle = pulseStart,
                sweepAngle = pulseSpan,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = thickness * 1.8f, cap = StrokeCap.Round),
            )
            drawArc(
                color = accent,
                startAngle = pulseStart,
                sweepAngle = pulseSpan,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcSize,
                style = Stroke(width = thickness, cap = StrokeCap.Round),
            )
        } else if (fill > 0.002f) {
            val sweep = DIAL_SWEEP_DEGREES * fill
            val sweepEndFraction = ((sweep + 8f) / 360f).coerceIn(0.05f, 0.95f)
            withTransform({ rotate(DIAL_START_DEGREES - 4f, pivot = dialCenter) }) {
                // Soft outer glass bloom arc.
                drawArc(
                    brush = Brush.sweepGradient(
                        0f to accent.copy(alpha = 0.04f),
                        sweepEndFraction to accent.copy(alpha = if (light) 0.18f else 0.26f),
                        1f to Color.Transparent,
                        center = dialCenter,
                    ),
                    startAngle = 4f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = Stroke(width = thickness * 1.95f, cap = StrokeCap.Round),
                )
                // Crisp primary progress arc.
                drawArc(
                    brush = Brush.sweepGradient(
                        0f to accent.copy(alpha = 0.42f),
                        sweepEndFraction to accent,
                        1f to accent,
                        center = dialCenter,
                    ),
                    startAngle = 4f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = Stroke(width = thickness, cap = StrokeCap.Round),
                )
            }
        }

        // 5. Major & minor precision scale ticks + legible numeric stops.
        drawDialScale(
            dialCenter = dialCenter,
            radius = radius,
            arcRadius = arcRadius,
            thickness = thickness,
            fill = fill,
            scale = scale,
            accent = accent,
            trackColor = trackColor,
            measurer = measurer,
            labelStyle = labelStyle,
            labelColor = labelColor,
            activeLabelColor = activeLabelColor,
        )

        // 6. Tapered expressive needle + matte precision hub.
        drawDialNeedle(
            dialCenter = dialCenter,
            radius = radius,
            arcRadius = arcRadius,
            thickness = thickness,
            fill = fill,
            accent = accent,
            hubCoreColor = hubCoreColor,
            path = needlePath,
        )
    }
}

private fun DrawScope.drawDialScale(
    dialCenter: Offset,
    radius: Float,
    arcRadius: Float,
    thickness: Float,
    fill: Float,
    scale: SpeedScaleSpec,
    accent: Color,
    trackColor: Color,
    measurer: TextMeasurer,
    labelStyle: TextStyle,
    labelColor: Color,
    activeLabelColor: Color,
) {
    val ringOuter = arcRadius - thickness * 0.85f
    val majorLen = radius * 0.052f
    val minorLen = radius * 0.024f
    // Outer ring labels stay completely unobstructed by the needle at every angle including 0.
    val labelRadius = arcRadius + thickness * 0.85f + radius * 0.11f

    val fractions = scale.stops.map { SpeedtestHelpers.paceOfMbps(it, scale.ceilingMbps) }

    // Minor ticks between major stops.
    for (i in 0 until fractions.lastIndex) {
        val f0 = fractions[i]
        val f1 = fractions[i + 1]
        for (step in 1..2) {
            val f = f0 + (f1 - f0) * (step / 3f)
            val rad = (DIAL_START_DEGREES + DIAL_SWEEP_DEGREES * f) * PI.toFloat() / 180f
            val dir = Offset(cos(rad), sin(rad))
            drawLine(
                color = if (f <= fill + 0.004f) accent.copy(alpha = 0.65f) else trackColor.copy(alpha = 0.7f),
                start = dialCenter + dir * (ringOuter - minorLen),
                end = dialCenter + dir * ringOuter,
                strokeWidth = 1.2.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }

    // Major ticks and labels.
    scale.stops.forEachIndexed { index, stop ->
        val fraction = fractions[index]
        val rad = (DIAL_START_DEGREES + DIAL_SWEEP_DEGREES * fraction) * PI.toFloat() / 180f
        val dir = Offset(cos(rad), sin(rad))
        val reached = fraction <= fill + 0.005f && fill > 0.002f

        drawLine(
            color = if (reached) accent else trackColor,
            start = dialCenter + dir * (ringOuter - majorLen),
            end = dialCenter + dir * ringOuter,
            strokeWidth = 2.dp.toPx(),
            cap = StrokeCap.Round,
        )

        val text = SpeedtestHelpers.stopLabel(stop, index == scale.stops.lastIndex, scale.topPlusLabel)
        val measured = measurer.measure(text, labelStyle)
        val anchor = dialCenter + dir * labelRadius
        drawText(
            textLayoutResult = measured,
            color = if (reached) activeLabelColor else labelColor,
            topLeft = Offset(anchor.x - measured.size.width / 2f, anchor.y - measured.size.height / 2f),
        )
    }
}

private fun DrawScope.drawDialNeedle(
    dialCenter: Offset,
    radius: Float,
    arcRadius: Float,
    thickness: Float,
    fill: Float,
    accent: Color,
    hubCoreColor: Color,
    path: Path,
) {
    val rad = (DIAL_START_DEGREES + DIAL_SWEEP_DEGREES * fill) * PI.toFloat() / 180f
    val dir = Offset(cos(rad), sin(rad))
    val across = Offset(-dir.y, dir.x)
    val root = radius * 0.044f
    val tipHalf = root * 0.34f
    val tipLength = arcRadius - thickness * 1.08f
    val tip = dialCenter + dir * tipLength

    // Soft needle bloom underneath.
    drawLine(
        color = accent.copy(alpha = 0.22f),
        start = dialCenter,
        end = tip,
        strokeWidth = root * 2.1f,
        cap = StrokeCap.Round,
    )

    path.reset()
    path.moveTo(tip.x + across.x * tipHalf, tip.y + across.y * tipHalf)
    path.lineTo(dialCenter.x + across.x * root, dialCenter.y + across.y * root)
    path.lineTo(dialCenter.x - dir.x * root * 1.55f, dialCenter.y - dir.y * root * 1.55f)
    path.lineTo(dialCenter.x - across.x * root, dialCenter.y - across.y * root)
    path.lineTo(tip.x - across.x * tipHalf, tip.y - across.y * tipHalf)
    path.close()

    drawPath(path, color = accent)
    drawCircle(color = accent, radius = tipHalf, center = tip)

    // Precision multi-layer matte hub.
    drawCircle(color = accent.copy(alpha = 0.20f), radius = root * 2.55f, center = dialCenter)
    drawCircle(color = accent, radius = root * 1.55f, center = dialCenter)
    drawCircle(color = hubCoreColor, radius = root * 0.72f, center = dialCenter)
}

/* ── Live Sparkline / Area Waveform Panel ─────────────────────────────────────────────────── */

@Composable
private fun SpeedWaveformPanel(
    m: DesktopModel,
    speed: SpeedTestState,
    accent: Color,
    focus: SpeedDialFocus,
    routeUsesVpn: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val light = isLightTheme()
    val running = speed.running
    val isLiveTransfer = speed.phase == SpeedPhase.Download || speed.phase == SpeedPhase.Upload
    val hasHistory = speed.downloadSeries.size >= 2 || speed.uploadSeries.size >= 2

    val panelBg = scheme.onSurface.copy(alpha = if (light) 0.045f else 0.06f)

    Column(
        modifier
            .testTag("speed-waveform-panel")
            .clip(RoundedCornerShape(Radii.large))
            .background(panelBg)
            .padding(horizontal = if (compact) 12.dp else 14.dp, vertical = if (compact) 9.dp else 11.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                s.get(
                    if (isLiveTransfer) R.string.speedtest_waveform_title_live
                    else R.string.speedtest_waveform_title_history,
                ).uppercase(),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp),
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            when {
                isLiveTransfer && speed.series.isNotEmpty() -> {
                    val peak = speed.series.maxOrNull() ?: 0L
                    Text(
                        s.get(R.string.speedtest_peak_value, s.megabits(peak).toString()),
                        style = MonoStyle.copy(fontSize = 11.sp),
                        color = accent,
                        maxLines = 1,
                    )
                }
                !running && hasHistory -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (speed.downloadSeries.size >= 2) {
                            WaveformLegendDot(
                                label = "↓ ${s.megabits(speed.downloadBytesPerSecond).value}",
                                color = semantic.download,
                                emphasized = focus == SpeedDialFocus.Download,
                            )
                        }
                        if (speed.uploadSeries.size >= 2) {
                            WaveformLegendDot(
                                label = "↑ ${s.megabits(speed.uploadBytesPerSecond).value}",
                                color = semantic.upload,
                                emphasized = focus == SpeedDialFocus.Upload,
                            )
                        }
                    }
                }
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            when {
                isLiveTransfer -> {
                    SmoothAreaWaveform(
                        primarySeries = speed.series,
                        primaryColor = accent,
                        secondarySeries = emptyList(),
                        secondaryColor = Color.Transparent,
                        gridColor = scheme.onSurface.copy(alpha = 0.11f),
                        live = true,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (speed.series.size < 2) {
                        Text(
                            s.get(R.string.speedtest_waiting_samples),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                hasHistory -> {
                    val primarySeries = if (focus == SpeedDialFocus.Upload && speed.uploadSeries.size >= 2) {
                        speed.uploadSeries
                    } else {
                        speed.downloadSeries
                    }
                    val secondarySeries = if (focus == SpeedDialFocus.Upload && speed.uploadSeries.size >= 2) {
                        speed.downloadSeries
                    } else {
                        speed.uploadSeries
                    }
                    val primaryColor = if (focus == SpeedDialFocus.Upload && speed.uploadSeries.size >= 2) {
                        semantic.upload
                    } else {
                        semantic.download
                    }
                    val secondaryColor = if (focus == SpeedDialFocus.Upload && speed.uploadSeries.size >= 2) {
                        semantic.download
                    } else {
                        semantic.upload
                    }
                    SmoothAreaWaveform(
                        primarySeries = primarySeries,
                        primaryColor = primaryColor,
                        secondarySeries = secondarySeries,
                        secondaryColor = secondaryColor,
                        gridColor = scheme.onSurface.copy(alpha = 0.11f),
                        live = false,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                else -> {
                    SmoothAreaWaveform(
                        primarySeries = emptyList(),
                        primaryColor = accent,
                        secondarySeries = emptyList(),
                        secondaryColor = Color.Transparent,
                        gridColor = scheme.onSurface.copy(alpha = 0.10f),
                        live = false,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Text(
                        when (speed.phase) {
                            SpeedPhase.Latency -> s.get(R.string.speedtest_measuring_ping)
                            SpeedPhase.Failed -> speed.message?.takeIf { it.isNotBlank() } ?: s.get(R.string.speedtest_error_hint)
                            else -> if (compact) s.get(R.string.speedtest_waveform_empty)
                            else s.get(if (routeUsesVpn) R.string.speedtest_idle_hint_vpn else R.string.speedtest_idle_hint_direct)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (speed.phase == SpeedPhase.Failed) scheme.error else scheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
            }
        }

        // Sleek phase progress bar flush at the bottom of the waveform card while testing.
        if (running) {
            val progress by animateFloatAsState(
                targetValue = if (speed.phase == SpeedPhase.Latency) 0.18f else speed.phaseProgress.coerceIn(0.03f, 1f),
                animationSpec = tween(180),
                label = "waveform-progress",
            )
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(PillShape)
                    .background(scheme.onSurface.copy(alpha = 0.09f)),
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(if (LocalAnimationsActive.current) progress else speed.phaseProgress.coerceIn(0.05f, 1f))
                        .clip(PillShape)
                        .background(accent),
                )
            }
        }
    }
}

@Composable
private fun WaveformLegendDot(label: String, color: Color, emphasized: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(width = 10.dp, height = 2.5.dp).clip(RoundedCornerShape(2.dp)).background(color.copy(alpha = if (emphasized) 1f else 0.55f)))
        Text(
            label,
            style = MonoStyle.copy(fontSize = 11.sp),
            color = color.copy(alpha = if (emphasized) 1f else 0.70f),
            maxLines = 1,
        )
    }
}

@Composable
private fun SmoothAreaWaveform(
    primarySeries: List<Long>,
    primaryColor: Color,
    secondarySeries: List<Long>,
    secondaryColor: Color,
    gridColor: Color,
    live: Boolean,
    modifier: Modifier = Modifier,
) {
    val primaryPath = remember { Path() }
    val primaryFill = remember { Path() }
    val secondaryPath = remember { Path() }
    val secondaryFill = remember { Path() }

    Canvas(modifier) {
        val baseline = size.height - 2.dp.toPx()
        val midY = size.height * 0.5f

        drawLine(
            color = gridColor,
            start = Offset(0f, baseline),
            end = Offset(size.width, baseline),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 7f)),
        )
        drawLine(
            color = gridColor.copy(alpha = gridColor.alpha * 0.55f),
            start = Offset(0f, midY),
            end = Offset(size.width, midY),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 8f)),
        )

        val peak = maxOf(
            primarySeries.maxOrNull() ?: 0L,
            secondarySeries.maxOrNull() ?: 0L,
            1L,
        ).toFloat()

        // Draw secondary completed trace softly behind primary on shared scale.
        if (!live && secondarySeries.size >= 2) {
            val step = size.width / (secondarySeries.size - 1).coerceAtLeast(1).toFloat()
            val (firstX, lastX) = buildCubicTrace(
                path = secondaryPath,
                count = secondarySeries.size,
                xAt = { it * step },
                yAt = { baseline - (secondarySeries[it] / peak) * (baseline * 0.88f) },
            )
            secondaryFill.reset()
            secondaryFill.addPath(secondaryPath)
            secondaryFill.lineTo(lastX, baseline)
            secondaryFill.lineTo(firstX, baseline)
            secondaryFill.close()
            drawPath(
                path = secondaryFill,
                brush = Brush.verticalGradient(
                    listOf(secondaryColor.copy(alpha = 0.14f), Color.Transparent),
                ),
            )
            drawPath(
                path = secondaryPath,
                color = secondaryColor.copy(alpha = 0.55f),
                style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round),
            )
        }

        if (primarySeries.size < 2) return@Canvas

        val span = if (live) maxOf(WAVEFORM_LIVE_WINDOW, primarySeries.size) else primarySeries.size
        val step = size.width / (span - 1).coerceAtLeast(1).toFloat()
        val (firstX, lastX) = buildCubicTrace(
            path = primaryPath,
            count = primarySeries.size,
            xAt = { it * step },
            yAt = { baseline - (primarySeries[it] / peak) * (baseline * 0.88f) },
        )

        primaryFill.reset()
        primaryFill.addPath(primaryPath)
        primaryFill.lineTo(lastX, baseline)
        primaryFill.lineTo(firstX, baseline)
        primaryFill.close()
        drawPath(
            path = primaryFill,
            brush = Brush.verticalGradient(
                listOf(primaryColor.copy(alpha = 0.30f), primaryColor.copy(alpha = 0.02f)),
            ),
        )
        drawPath(
            path = primaryPath,
            color = primaryColor,
            style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
        )

        if (live) {
            val headY = baseline - (primarySeries.last() / peak) * (baseline * 0.88f)
            drawCircle(color = primaryColor.copy(alpha = 0.25f), radius = 6.dp.toPx(), center = Offset(lastX, headY))
            drawCircle(color = primaryColor, radius = 3.dp.toPx(), center = Offset(lastX, headY))
        }
    }
}

private const val WAVEFORM_LIVE_WINDOW = 56

private inline fun buildCubicTrace(
    path: Path,
    count: Int,
    xAt: (Int) -> Float,
    yAt: (Int) -> Float,
): Pair<Float, Float> {
    path.reset()
    val firstX = xAt(0)
    var prevX = firstX
    var prevY = yAt(0)
    path.moveTo(prevX, prevY)
    for (i in 1 until count) {
        val cx = xAt(i)
        val cy = yAt(i)
        val midX = (prevX + cx) / 2f
        path.cubicTo(midX, prevY, midX, cy, cx, cy)
        prevX = cx
        prevY = cy
    }
    return firstX to prevX
}

/* ── Structured Metric Cards ──────────────────────────────────────────────────────────────── */

@Composable
private fun PingMetricCard(
    m: DesktopModel,
    speed: SpeedTestState,
    compact: Boolean,
    inlineRow: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val hasPing = speed.latencyMillis > 0
    val isActive = speed.phase == SpeedPhase.Latency
    val pingColor = if (hasPing) SpeedtestHelpers.latencyQualityColor(speed.latencyMillis, semantic) else scheme.onSurfaceVariant

    val activeRing = if (isActive) {
        Modifier.border(BorderStroke(1.5.dp, semantic.connecting), TileShape)
    } else {
        Modifier
    }

    GlassPanel(
        modifier = modifier
            .testTag("speed-card-ping")
            .semantics(mergeDescendants = true) {}
            .then(activeRing),
        shape = TileShape,
        padding = PaddingValues(if (compact) 12.dp else 18.dp),
        spacing = if (compact) 6.dp else 10.dp,
    ) {
        if (inlineRow) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetricBadgeIcon(Icons.Rounded.NetworkPing, if (hasPing) pingColor else semantic.connecting, size = 30.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Kicker(s.get(R.string.speedtest_phase_ping_badge))
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (hasPing) speed.latencyMillis.toString() else "—",
                            style = MonoStyle.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                            color = if (hasPing) pingColor else scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        if (hasPing) {
                            Text(
                                s.get(R.string.unit_millis),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 1.dp),
                            )
                        }
                    }
                }
                Box(Modifier.width(1.dp).height(24.dp).background(scheme.onSurface.copy(alpha = 0.08f)))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Kicker(s.get(R.string.speedtest_metric_jitter))
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (speed.jitterMillis > 0) speed.jitterMillis.toString() else if (hasPing) "0" else "—",
                            style = MonoStyle.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                            color = if (hasPing) scheme.onSurface else scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        if (hasPing) {
                            Text(
                                s.get(R.string.unit_millis),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 1.dp),
                            )
                        }
                    }
                }
                if (hasPing) {
                    Text(
                        s.get(SpeedtestHelpers.latencyQualityRes(speed.latencyMillis)),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = pingColor,
                        maxLines = 1,
                    )
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 7.dp else 10.dp),
            ) {
                MetricBadgeIcon(Icons.Rounded.NetworkPing, if (hasPing) pingColor else semantic.connecting, size = if (compact) 28.dp else 34.dp)
                Kicker(
                    s.get(if (compact) R.string.speedtest_phase_ping_badge else R.string.speedtest_metric_ping),
                    Modifier.weight(1f),
                )
                if (hasPing) {
                    Text(
                        s.get(SpeedtestHelpers.latencyQualityRes(speed.latencyMillis)),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = pingColor,
                        maxLines = 1,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (hasPing) speed.latencyMillis.toString() else "—",
                            style = DisplayFigures.copy(
                                fontSize = if (compact) 22.sp else 26.sp,
                                lineHeight = if (compact) 26.sp else 30.sp,
                            ),
                            color = if (hasPing) pingColor else scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        if (hasPing) {
                            Text(
                                s.get(R.string.unit_millis),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 3.dp),
                            )
                        }
                    }
                    Text(
                        s.get(R.string.speed_phase_latency),
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Box(Modifier.width(1.dp).height(34.dp).background(scheme.onSurface.copy(alpha = 0.08f)))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (speed.jitterMillis > 0) speed.jitterMillis.toString() else if (hasPing) "0" else "—",
                            style = DisplayFigures.copy(
                                fontSize = if (compact) 22.sp else 26.sp,
                                lineHeight = if (compact) 26.sp else 30.sp,
                            ),
                            color = if (hasPing) scheme.onSurface else scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        if (hasPing) {
                            Text(
                                s.get(R.string.unit_millis),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 3.dp),
                            )
                        }
                    }
                    Text(
                        s.get(R.string.speedtest_metric_jitter),
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ThroughputMetricCard(
    m: DesktopModel,
    title: String,
    icon: ImageVector,
    accent: Color,
    valueBytes: Long,
    peakBytes: Long,
    samples: List<Long>,
    isLive: Boolean,
    isFocused: Boolean,
    clickable: Boolean,
    compact: Boolean,
    showSparkline: Boolean,
    testTagName: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val hasValue = valueBytes > 0L
    val value: ValueAndUnit? = remember(valueBytes, s.russian) { if (hasValue) s.megabits(valueBytes) else null }
    val peak: ValueAndUnit? = remember(peakBytes, s.russian) { if (peakBytes > 0L) s.megabits(peakBytes) else null }

    val highlighted = isLive || isFocused
    val ringColor by animateColorAsState(
        if (highlighted) accent.copy(alpha = if (isLive) 0.9f else 0.55f) else Color.Transparent,
        colorTween(),
        label = "metric-ring",
    )
    val tint = glassTint(if (hovered && clickable) 0.86f else GlassAlpha)

    GlassPanel(
        modifier = modifier
            .testTag(testTagName)
            .semantics(mergeDescendants = true) { selected = isFocused }
            .pressMorph(interaction, clickable)
            .then(if (highlighted) Modifier.border(BorderStroke(1.5.dp, ringColor), TileShape) else Modifier)
            .then(
                if (clickable) Modifier
                    .hoverable(interaction)
                    .clickable(interaction, indication = null, role = Role.Tab, onClick = onClick)
                else Modifier,
            ),
        shape = TileShape,
        tint = tint,
        padding = PaddingValues(if (compact) 12.dp else 18.dp),
        spacing = if (compact) 6.dp else 10.dp,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp),
        ) {
            MetricBadgeIcon(icon, accent, size = if (compact) 28.dp else 34.dp)
            Kicker(title, Modifier.weight(1f))
            when {
                peak != null -> {
                    val peakText = if (compact) {
                        "${s.get(R.string.speedtest_peak_short)} ${peak.value}"
                    } else {
                        s.get(R.string.speedtest_peak_value, peak.toString())
                    }
                    Text(
                        peakText,
                        style = MonoStyle.copy(fontSize = 11.5.sp),
                        color = if (isLive) accent else scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                isLive -> LoadingIndicator(Modifier.size(13.dp), color = accent)
            }
        }

        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    value?.value ?: "—",
                    style = DisplayFigures.copy(
                        fontSize = if (compact) 22.sp else 28.sp,
                        lineHeight = if (compact) 26.sp else 32.sp,
                    ),
                    color = if (hasValue) accent else scheme.onSurfaceVariant,
                    maxLines = 1,
                )
                if (value != null) {
                    Text(
                        value.unit,
                        style = MaterialTheme.typography.labelSmall,
                        color = accent.copy(alpha = 0.80f),
                        modifier = Modifier.padding(bottom = 3.dp),
                        maxLines = 1,
                    )
                }
            }
            Text(
                when {
                    isLive -> s.get(R.string.speedtest_live_label)
                    hasValue -> s.get(R.string.speedtest_avg_label)
                    else -> s.get(R.string.unit_megabits_per_second)
                },
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (isLive) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (isLive) accent else scheme.onSurfaceVariant,
                maxLines = 1,
            )
        }

        if (showSparkline) {
            Spacer(Modifier.weight(1f, fill = true))
            MiniSparkline(
                samples = samples,
                accent = accent,
                gridColor = scheme.onSurface.copy(alpha = 0.09f),
                modifier = Modifier.fillMaxWidth().height(34.dp),
            )
        }
    }
}

@Composable
private fun MiniSparkline(
    samples: List<Long>,
    accent: Color,
    gridColor: Color,
    modifier: Modifier = Modifier,
) {
    val linePath = remember { Path() }
    val fillPath = remember { Path() }
    Canvas(modifier) {
        val baseline = size.height - 1.dp.toPx()
        drawLine(
            color = gridColor,
            start = Offset(0f, baseline),
            end = Offset(size.width, baseline),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 6f)),
        )
        if (samples.size < 2) return@Canvas
        val peak = (samples.maxOrNull() ?: 1L).coerceAtLeast(1L).toFloat()
        val step = size.width / (samples.size - 1).coerceAtLeast(1).toFloat()
        val (firstX, lastX) = buildCubicTrace(
            path = linePath,
            count = samples.size,
            xAt = { it * step },
            yAt = { baseline - (samples[it] / peak) * (baseline * 0.88f) },
        )
        fillPath.reset()
        fillPath.addPath(linePath)
        fillPath.lineTo(lastX, baseline)
        fillPath.lineTo(firstX, baseline)
        fillPath.close()
        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(listOf(accent.copy(alpha = 0.24f), Color.Transparent)),
        )
        drawPath(linePath, color = accent, style = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round))
    }
}

@Composable
private fun MetricBadgeIcon(icon: ImageVector, accent: Color, size: Dp = 34.dp) {
    Box(
        Modifier
            .size(size)
            .clip(MaterialShapes.Cookie9Sided.toShape())
            .background(accent.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(size * 0.54f), tint = accent)
    }
}

/* ── Connection / Endpoint Context & Error Card ───────────────────────────────────────────── */

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ContextOrErrorCard(
    m: DesktopModel,
    speed: SpeedTestState,
    isConnected: Boolean,
    connectedNode: ProxyNode?,
    copied: Boolean,
    compact: Boolean,
    wideRow: Boolean,
    controlsEnabled: Boolean,
    onCopy: () -> Unit,
    onReset: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val s = m.strings
    val scheme = MaterialTheme.colorScheme

    if (speed.phase == SpeedPhase.Failed) {
        GlassPanel(
            modifier = modifier.testTag("speed-error-card"),
            shape = TileShape,
            padding = PaddingValues(if (compact) 14.dp else 16.dp),
            spacing = 8.dp,
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(MaterialShapes.Cookie9Sided.toShape())
                        .background(scheme.errorContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.WifiOff, null, Modifier.size(20.dp), tint = scheme.onErrorContainer)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        s.get(R.string.speedtest_error_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = scheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        speed.message?.takeIf { it.isNotBlank() } ?: s.get(R.string.speedtest_error_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                SquareToolbarButton(
                    icon = Icons.Rounded.Refresh,
                    contentDescription = s.get(R.string.action_retry),
                    onClick = onRetry,
                    modifier = Modifier.testTag("speed-error-retry"),
                    label = s.get(R.string.action_retry),
                    size = if (compact) 36.dp else 40.dp,
                    tonal = true,
                    enabled = controlsEnabled,
                )
            }
        }
        return
    }

    val routeLabel = when {
        speed.running || speed.hasResult -> SpeedtestHelpers.measuredRouteLabel(s, speed)
        isConnected && connectedNode != null -> s.get(R.string.speed_through_server, connectedNode.name)
        isConnected -> s.get(R.string.speed_through_tunnel)
        else -> s.get(R.string.speedtest_context_route_direct)
    }
    val routeChangedAfterTest = speed.hasResult && !speed.running && (speed.throughTunnel != isConnected)
    val streamsText = s.get(R.string.speedtest_context_streams_value, SPEEDTEST_STREAMS)

    GlassPanel(
        modifier = modifier.testTag("speed-card-context"),
        shape = TileShape,
        padding = PaddingValues(if (compact) 12.dp else 16.dp),
        spacing = if (compact) 6.dp else 10.dp,
    ) {
        if (wideRow) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Kicker(s.get(R.string.speedtest_context_title))
                    Text(
                        rememberEmojiText(routeLabel, 13.sp),
                        style = MaterialTheme.typography.titleSmall,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "$SPEEDTEST_HOST · $streamsText",
                        style = MonoStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (speed.hasResult && !speed.running) {
                    CopyAndResetControls(m, copied, compact, onCopy, onReset)
                }
            }
        } else {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Kicker(s.get(R.string.speedtest_context_title), Modifier.weight(1f))
                Text(
                    SPEEDTEST_HOST,
                    style = MonoStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    rememberEmojiText(routeLabel, 13.sp),
                    style = MaterialTheme.typography.titleSmall,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    streamsText,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                )
                if (routeChangedAfterTest) {
                    Text(
                        rememberEmojiText(
                            s.get(R.string.speedtest_result_route_changed, SpeedtestHelpers.measuredRouteLabel(s, speed)),
                            11.sp,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (speed.hasResult && !speed.running) {
                CopyAndResetControls(m, copied, compact = false, onCopy = onCopy, onReset = onReset)
            }
        }
    }
}

@Composable
private fun CopyAndResetControls(
    m: DesktopModel,
    copied: Boolean,
    compact: Boolean,
    onCopy: () -> Unit,
    onReset: () -> Unit,
) {
    val s = m.strings
    val buttonHeight = if (compact) 34.dp else 38.dp
    Row(
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        YumiTooltipArea(
            text = s.get(R.string.speedtest_copy_tooltip),
            position = TooltipPosition.AboveCenter,
            gap = 8.dp,
        ) {
            AnimatedContent(
                targetState = copied,
                transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
                label = "copy-state",
            ) { isCopied ->
                ConnectedGroupButton(
                    label = s.get(if (isCopied) R.string.speedtest_copied else R.string.speedtest_copy_result),
                    icon = if (isCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    shape = connectedSegmentShape(index = 0, count = 2, outer = 12.dp, inner = 4.dp),
                    onClick = onCopy,
                    modifier = Modifier.testTag("speed-copy-button"),
                    tonal = true,
                    height = buttonHeight,
                )
            }
        }
        YumiTooltipArea(
            text = s.get(R.string.speedtest_reset),
            position = TooltipPosition.AboveCenter,
            gap = 8.dp,
        ) {
            ConnectedGroupButton(
                label = null,
                icon = Icons.Rounded.RestartAlt,
                shape = connectedSegmentShape(index = 1, count = 2, outer = 12.dp, inner = 4.dp),
                onClick = onReset,
                modifier = Modifier.testTag("speed-reset-button"),
                height = buttonHeight,
                contentDescription = s.get(R.string.speedtest_reset),
            )
        }
    }
}
