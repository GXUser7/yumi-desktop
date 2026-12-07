package com.yumi.desktop

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.Strings
import com.mydrop.vpn.shared.R
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class SpeedtestScreenTest {

    private class StaticStatusBackend(var currentStatus: ServiceStatus = ServiceStatus(state = "disconnected", geoReady = true)) : TunnelBackend {
        override suspend fun request(request: ServiceRequest): ServiceStatus = currentStatus
    }

    private fun sampleNode(name: String = "🇳🇱 Нидерланды · Амстердам"): ProxyNode = ProxyNode(
        id = "",
        name = name,
        server = "198.51.100.10",
        port = 443,
        settings = ProxySettings.Vless("11111111-2222-3333-4444-555555555555", flow = "xtls-rprx-vision"),
        tls = TlsOptions(serverName = "nl.example.com", fingerprint = "chrome"),
    ).identified()

    /* ── Pure unit tests for non-linear dial scale, peaks & summary formatting ──────────── */

    @Test fun nonLinearScaleKeepsBoth15MbpsAnd600MbpsLivelyAndMonotonic() {
        val standard = SpeedtestHelpers.scaleFor(180f)
        assertEquals(500f, standard.ceilingMbps)
        assertEquals("0", SpeedtestHelpers.stopLabel(0f, isTop = false, topPlusLabel = true))
        assertEquals("500+", SpeedtestHelpers.stopLabel(500f, isTop = true, topPlusLabel = true))

        val pace15 = SpeedtestHelpers.paceOfMbps(15f, standard.ceilingMbps)
        val pace50 = SpeedtestHelpers.paceOfMbps(50f, standard.ceilingMbps)
        val pace250 = SpeedtestHelpers.paceOfMbps(250f, standard.ceilingMbps)
        assertTrue(pace15 in 0.18f..0.30f, "15 Mbps should sit vividly on the scale, got $pace15")
        assertTrue(pace50 > pace15 && pace250 > pace50)
        assertEquals(1f, SpeedtestHelpers.paceOfMbps(500f, standard.ceilingMbps), 0.001f)

        val gigabit = SpeedtestHelpers.scaleFor(620f)
        assertEquals(1000f, gigabit.ceilingMbps)
        assertEquals("1000+", SpeedtestHelpers.stopLabel(1000f, isTop = true, topPlusLabel = true))
        val pace600 = SpeedtestHelpers.paceOfMbps(600f, gigabit.ceilingMbps)
        assertTrue(pace600 in 0.80f..0.95f, "600 Mbps should sit cleanly below 1000+ ceiling, got $pace600")
    }

    @Test fun peakAndDialSelectionAndSummaryWorkAcrossPhases() {
        val dlSeries = listOf(18_000_000L, 32_000_000L, 42_500_000L, 38_000_000L) // peak 340 Mbps
        val ulSeries = listOf(9_000_000L, 19_000_000L, 17_500_000L) // peak 152 Mbps
        val doneState = SpeedTestState(
            phase = SpeedPhase.Done,
            downloadBytesPerSecond = 37_500_000L, // 300 Mbps
            uploadBytesPerSecond = 17_500_000L, // 140 Mbps
            latencyMillis = 34,
            jitterMillis = 4,
            throughTunnel = true,
            serverName = "DE Frankfurt",
            downloadSeries = dlSeries,
            uploadSeries = ulSeries,
        )
        assertEquals(42_500_000L, SpeedtestHelpers.peakDownloadBytes(doneState))
        assertEquals(19_000_000L, SpeedtestHelpers.peakUploadBytes(doneState))
        assertEquals(37_500_000L, SpeedtestHelpers.dialBytesPerSecond(doneState, SpeedDialFocus.Download))
        assertEquals(17_500_000L, SpeedtestHelpers.dialBytesPerSecond(doneState, SpeedDialFocus.Upload))
        assertEquals(R.string.speedtest_quality_fast, SpeedtestHelpers.latencyQualityRes(34))
        assertEquals(R.string.speedtest_quality_good, SpeedtestHelpers.latencyQualityRes(110))
        assertEquals(R.string.speedtest_quality_slow, SpeedtestHelpers.latencyQualityRes(220))

        val ruSummary = SpeedtestHelpers.formatSummary(Strings { AppLanguage.Russian }, doneState)
        assertTrue(ruSummary.contains("DE Frankfurt"), ruSummary)
        assertTrue(ruSummary.contains("300"), ruSummary)
        assertTrue(ruSummary.contains("140"), ruSummary)
        assertTrue(ruSummary.contains("34"), ruSummary)

        val enSummary = SpeedtestHelpers.formatSummary(Strings { AppLanguage.English }, doneState.copy(throughTunnel = false, serverName = null))
        assertTrue(enSummary.contains("Direct internet"), enSummary)
        assertTrue(enSummary.contains("300 Mbps"), enSummary)
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Test fun tooltipPlacementsStayStrictlyOutsideAnchorBounds() {
        val anchor = IntRect(left = 400, top = 200, right = 560, bottom = 240)
        val window = IntSize(1200, 800)
        val popup = IntSize(180, 32)
        var belowPos: androidx.compose.ui.unit.IntOffset? = null
        var abovePos: androidx.compose.ui.unit.IntOffset? = null

        runComposeUiTest {
            setContent {
                val belowProvider = SpeedTooltipBelow.positionProvider(Offset.Zero)
                val aboveProvider = SpeedTooltipAbove.positionProvider(Offset.Zero)
                belowPos = belowProvider.calculatePosition(anchor, window, LayoutDirection.Ltr, popup)
                abovePos = aboveProvider.calculatePosition(anchor, window, LayoutDirection.Ltr, popup)
            }
            waitForIdle()
        }

        val below = assertNotNull(belowPos)
        assertTrue(below.y >= anchor.bottom + 8, "Below tooltip must not overlap anchor: y=${below.y}, anchor.bottom=${anchor.bottom}")

        val above = assertNotNull(abovePos)
        assertTrue(above.y + popup.height <= anchor.top - 8, "Above tooltip must not overlap anchor: bottom=${above.y + popup.height}, anchor.top=${anchor.top}")
    }

    /* ── Compose UI tests: Idle, Running Download/Upload, Completed, Error, Responsive ──── */

    @Test fun idleStateShowsVpnOrDirectPathClearlyAndDisablesWhileSwitching() {
        val directory = Files.createTempDirectory("yumi-speed-idle-").toFile()
        val backend = StaticStatusBackend(ServiceStatus(state = "disconnected", geoReady = true))
        val model = DesktopModel(backend, directory)
        model.settings.update { it.copy(deviceId = "speed-ui", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        val node = sampleNode("🇳🇱 Нидерланды · Амстердам")
        model.profiles.addNodes(listOf(node))
        model.profiles.selectNode(node.id)
        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(1200.dp, 800.dp)) {
                            YumiApp(model, initialPage = Page.Speed)
                        }
                    }
                }
                // Direct (disconnected) idle state (Exception-Based UI: no "Готов" slop badge)
                onNodeWithTag("page-header").assertIsDisplayed()
                onNodeWithTag("page-title").assertTextEquals("Спидометр")
                onNodeWithTag("speed-path-pill").assertTextContains("Напрямую", substring = true)
                onNodeWithTag("speed-readout-value").assertTextEquals("0")
                onNodeWithTag("speed-action-button").assertIsEnabled().assertTextContains("Замерить")
                onNodeWithTag("speed-phase-badge").assertDoesNotExist()
                onNodeWithText("Готов", substring = true).assertDoesNotExist()

                // Connected via VPN idle state
                runOnIdle {
                    val connected = ServiceStatus(state = "connected", nodeId = node.id, connectedAt = System.currentTimeMillis(), geoReady = true)
                    backend.currentStatus = connected
                    model.activeNode.value = node
                    model.status.value = connected
                }
                onNodeWithTag("speed-path-pill").assertTextContains("Через VPN", substring = true)
                onNodeWithTag("speed-path-pill").assertTextContains("Нидерланды", substring = true)
                onNodeWithTag("speed-action-button").assertIsEnabled()

                // Switching state disables start button
                runOnIdle {
                    val switching = ServiceStatus(state = "connecting", nodeId = node.id, geoReady = true)
                    backend.currentStatus = switching
                    model.status.value = switching
                }
                onNodeWithTag("speed-path-pill").assertTextContains("переключается", substring = true)
                onNodeWithTag("speed-action-button").assertIsNotEnabled()
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun runningDownloadAndUploadStatesDisplayLiveMetricsAndStopAction() {
        val directory = Files.createTempDirectory("yumi-speed-running-").toFile()
        val node = sampleNode("🇩🇪 Германия · Франкфурт")
        val connected = ServiceStatus(state = "connected", nodeId = node.id, connectedAt = System.currentTimeMillis(), geoReady = true)
        val model = DesktopModel(StaticStatusBackend(connected), directory)
        model.settings.update { it.copy(deviceId = "speed-run", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        model.profiles.addNodes(listOf(node))
        model.activeNode.value = node
        model.status.value = connected

        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(1200.dp, 800.dp)) {
                            YumiApp(model, initialPage = Page.Speed)
                        }
                    }
                }

                // Download running
                runOnIdle {
                    model.speed.value = SpeedTestState(
                        phase = SpeedPhase.Download,
                        liveBytesPerSecond = 35_000_000L, // 280 Mbps
                        phaseProgress = 0.62f,
                        latencyMillis = 36,
                        jitterMillis = 3,
                        throughTunnel = true,
                        serverName = node.name,
                        series = listOf(12_000_000L, 26_000_000L, 38_000_000L, 35_000_000L),
                    )
                }
                onNodeWithTag("speed-action-button").assertIsEnabled().assertTextContains("Остановить")
                onNodeWithTag("speed-readout-value").assertTextEquals("280")
                onNodeWithTag("speed-phase-status").assertTextEquals("62%")
                onNodeWithTag("speed-card-ping").assertTextContains("36", substring = true)
                onNodeWithTag("speed-card-download").assertTextContains("280", substring = true)
                onNodeWithTag("speed-waveform-panel").assertIsDisplayed()

                // Upload running
                runOnIdle {
                    model.speed.value = model.speed.value.copy(
                        phase = SpeedPhase.Upload,
                        downloadBytesPerSecond = 34_000_000L, // 272 Mbps
                        liveBytesPerSecond = 16_500_000L, // 132 Mbps
                        phaseProgress = 0.45f,
                        downloadSeries = listOf(12_000_000L, 26_000_000L, 38_000_000L, 35_000_000L),
                        series = listOf(10_000_000L, 15_000_000L, 16_500_000L),
                    )
                }
                onNodeWithTag("speed-readout-value").assertTextEquals("132")
                onNodeWithTag("speed-phase-status").assertTextEquals("45%")
                onNodeWithTag("speed-card-download").assertTextContains("272", substring = true)
                onNodeWithTag("speed-card-upload").assertTextContains("132", substring = true)

                // Clicking Stop cancels back to Idle
                onNodeWithTag("speed-action-button").performClick()
                runOnIdle { assertEquals(SpeedPhase.Idle, model.speed.value.phase) }
                onNodeWithTag("speed-action-button").assertTextContains("Замерить")
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun completedStateSupportsDialFocusSwitchingCopyAndReset() {
        val directory = Files.createTempDirectory("yumi-speed-done-").toFile()
        val node = sampleNode("🇳🇱 Нидерланды · Амстердам")
        val connected = ServiceStatus(state = "connected", nodeId = node.id, connectedAt = System.currentTimeMillis(), geoReady = true)
        val model = DesktopModel(StaticStatusBackend(connected), directory)
        model.settings.update { it.copy(deviceId = "speed-done", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        model.profiles.addNodes(listOf(node))
        model.activeNode.value = node
        model.status.value = connected
        model.speed.value = SpeedTestState(
            phase = SpeedPhase.Done,
            phaseProgress = 1f,
            downloadBytesPerSecond = 39_000_000L, // 312 Mbps
            uploadBytesPerSecond = 18_500_000L, // 148 Mbps
            latencyMillis = 34,
            jitterMillis = 4,
            throughTunnel = true,
            serverName = node.name,
            downloadSeries = listOf(22_000_000L, 35_000_000L, 42_500_000L, 39_000_000L),
            uploadSeries = listOf(11_000_000L, 17_000_000L, 21_000_000L, 18_500_000L),
        )
        var copiedText: String? = null

        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        YumiTheme(model.settings.value) {
                            Box(Modifier.requiredSize(1100.dp, 760.dp)) {
                                SpeedtestScreen(model, onCopyText = { text -> copiedText = text; true })
                            }
                        }
                    }
                }

                // Default dial focus is Download (312 Mbps) — no "Готово" slop badge
                onNodeWithTag("speed-readout-value").assertTextEquals("312")
                onNodeWithTag("speed-action-button").assertTextContains("Ещё раз")
                onNodeWithTag("speed-phase-badge").assertDoesNotExist()
                onNodeWithText("Готово").assertDoesNotExist()
                onNodeWithTag("speed-card-ping").assertTextContains("34", substring = true)
                onNodeWithTag("speed-card-ping").assertTextContains("Отлично", substring = true)
                onNodeWithTag("speed-card-download").assertIsSelected()

                // Click Upload card -> dial focuses Upload (148 Mbps)
                onNodeWithTag("speed-card-upload").performClick()
                onNodeWithTag("speed-readout-value").assertTextEquals("148")
                onNodeWithTag("speed-card-upload").assertIsSelected()

                // Click Download card -> back to 312 Mbps
                onNodeWithTag("speed-card-download").performClick()
                onNodeWithTag("speed-readout-value").assertTextEquals("312")

                // Click Copy -> formats & copies summary, updates label to Скопировано
                onNodeWithTag("speed-copy-button").performClick()
                val captured = assertNotNull(copiedText)
                assertTrue(captured.contains("312"), captured)
                assertTrue(captured.contains("148"), captured)
                assertTrue(captured.contains("34"), captured)
                onNodeWithTag("speed-copy-button").assertTextContains("Скопировано")

                // Click Reset -> returns cleanly to Idle
                onNodeWithTag("speed-reset-button").performClick()
                runOnIdle { assertEquals(SpeedPhase.Idle, model.speed.value.phase) }
                onNodeWithTag("speed-readout-value").assertTextEquals("0")
                onNodeWithTag("speed-copy-button").assertDoesNotExist()
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun errorStateShowsFailureCardAndPreservesPartialMeasurements() {
        val directory = Files.createTempDirectory("yumi-speed-error-").toFile()
        val model = DesktopModel(StaticStatusBackend(), directory)
        model.settings.update { it.copy(deviceId = "speed-err", subscriptionAutoUpdate = false, language = AppLanguage.English) }
        model.speed.value = SpeedTestState(
            phase = SpeedPhase.Failed,
            latencyMillis = 48,
            jitterMillis = 7,
            downloadBytesPerSecond = 21_500_000L, // 172 Mbps
            throughTunnel = true,
            serverName = "FI Helsinki",
            message = "Socket read timed out during upload",
            downloadSeries = listOf(14_000_000L, 20_000_000L, 21_500_000L),
        )

        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(1200.dp, 800.dp)) {
                            YumiApp(model, initialPage = Page.Speed)
                        }
                    }
                }
                onNodeWithTag("page-title").assertTextEquals("Speedtest")
                onNodeWithTag("speed-error-card").assertIsDisplayed()
                onNodeWithTag("speed-error-card").assert(hasAnyDescendant(hasText("Measurement failed", substring = true)))
                onNodeWithTag("speed-error-card").assert(hasAnyDescendant(hasText("Socket read timed out", substring = true)))
                onNodeWithTag("speed-error-retry").assertIsDisplayed().assertIsEnabled()
                onNodeWithTag("speed-action-button").assertTextContains("Retry")
                onNodeWithTag("speed-card-ping").assertTextContains("48", substring = true)
                onNodeWithTag("speed-card-download").assertTextContains("172", substring = true)
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun narrowAndCompactWindowSizesRenderAllCoreCardsCleanly() {
        val directory = Files.createTempDirectory("yumi-speed-resp-").toFile()
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update { it.copy(deviceId = "speed-resp", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        model.speed.value = SpeedTestState(
            phase = SpeedPhase.Done,
            phaseProgress = 1f,
            downloadBytesPerSecond = 26_250_000L, // 210 Mbps
            uploadBytesPerSecond = 11_750_000L, // 94 Mbps
            latencyMillis = 42,
            jitterMillis = 5,
            throughTunnel = false,
            downloadSeries = listOf(16_000_000L, 25_000_000L, 28_000_000L, 26_250_000L),
            uploadSeries = listOf(8_000_000L, 12_000_000L, 11_750_000L),
        )

        try {
            for ((w, h) in listOf(860 to 720, 680 to 600)) {
                runComposeUiTest {
                    setContent {
                        CompositionLocalProvider(
                            LocalAnimationsActive provides false,
                            LocalBackdropDispatcher provides Dispatchers.Unconfined,
                        ) {
                            Box(Modifier.requiredSize(w.dp, h.dp)) {
                                YumiApp(model, initialPage = Page.Speed)
                            }
                        }
                    }
                    onNodeWithTag("page-header").assertIsDisplayed()
                    onNodeWithTag("speed-hero-card").assertIsDisplayed()
                    onNodeWithTag("speed-dial-canvas").assertIsDisplayed()
                    onNodeWithTag("speed-phase-badge").assertDoesNotExist()
                    onNodeWithTag("speed-card-download").assertIsDisplayed()
                    onNodeWithTag("speed-card-upload").assertIsDisplayed()
                    onNodeWithTag("speed-action-button").assertIsDisplayed().assertIsEnabled()
                }
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }
}
