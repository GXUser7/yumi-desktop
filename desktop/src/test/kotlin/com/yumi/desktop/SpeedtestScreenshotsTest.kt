package com.yumi.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.model.*
import com.yumi.desktop.model.Palette
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

@Suppress("DEPRECATION")
class SpeedtestScreenshotsTest {

    private fun buildNode(name: String): ProxyNode = ProxyNode(
        id = "",
        name = name,
        server = "198.51.100.12",
        port = 443,
        settings = ProxySettings.Vless(
            uuid = "11111111-2222-3333-4444-000000000042",
            flow = "xtls-rprx-vision",
        ),
        tls = TlsOptions(
            serverName = "nl.example.com",
            fingerprint = "chrome",
            reality = RealityOptions("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "0a"),
        ),
    ).identified()

    private fun sampleDownloadSeries(scale: Double = 1.0): List<Long> = listOf(
        14.2, 22.8, 31.5, 36.4, 38.9, 41.2, 42.6, 40.8, 39.5, 41.9,
        43.1, 40.4, 38.7, 39.9, 41.5, 40.1, 39.2, 38.8, 39.6, 40.3,
    ).map { (it * 1_000_000.0 * scale).toLong() }

    private fun sampleUploadSeries(scale: Double = 1.0): List<Long> = listOf(
        8.4, 13.1, 16.5, 18.2, 19.8, 20.6, 19.4, 18.9, 19.7, 21.1,
        20.2, 18.6, 19.1, 18.8, 19.3, 18.5,
    ).map { (it * 1_000_000.0 * scale).toLong() }

    private fun renderSceneToPng(
        width: Int,
        height: Int,
        theme: ThemeMode,
        language: AppLanguage,
        outFile: File?,
        connected: Boolean = true,
        serverName: String = "🇳🇱 Нидерланды · Амстердам",
        stateBuilder: (ProxyNode?) -> SpeedTestState,
    ) {
        val directory = Files.createTempDirectory("yumi-speed-shot-").toFile()
        val node = buildNode(serverName)
        val now = System.currentTimeMillis()
        val fixedStatus = if (connected) {
            ServiceStatus(
                state = "connected",
                nodeId = node.id,
                connectedAt = now - 620_000,
                geoReady = true,
            )
        } else {
            ServiceStatus(state = "disconnected", geoReady = true)
        }
        val backend = object : TunnelBackend {
            override suspend fun request(request: ServiceRequest): ServiceStatus = fixedStatus
        }
        val model = DesktopModel(
            backend = backend,
            directory = directory,
            measureLatency = { n, _ -> LatencyResult(n.id, 34, now) },
        )
        model.settings.update {
            it.copy(
                deviceId = "speed-shot",
                themeMode = theme,
                language = language,
                subscriptionAutoUpdate = false,
            )
        }
        model.desktop.update {
            it.copy(
                palette = Palette.Glacier,
                liveBackdrop = false,
            )
        }
        model.profiles.addNodes(listOf(node))
        model.profiles.selectNode(node.id)
        if (connected) {
            model.activeNode.value = node
            model.status.value = fixedStatus
            model.connectionHealth.value = ConnectionHealth.Reachable
            model.activeLatency.value = LatencyResult(node.id, 34, now)
        } else {
            model.status.value = fixedStatus
        }
        model.speed.value = stateBuilder(if (connected) node else null)

        val scene = ImageComposeScene(width = width, height = height, density = Density(1f)) {
            CompositionLocalProvider(
                LocalAnimationsActive provides true,
                LocalBackdropDispatcher provides Dispatchers.Unconfined,
            ) {
                Box(Modifier.requiredSize(width.dp, height.dp)) {
                    YumiApp(model, Page.Speed)
                }
            }
        }
        try {
            var time = 0L
            // Advance ~650ms so spring-animated dial needle & colors settle cleanly.
            repeat(40) {
                Snapshot.sendApplyNotifications()
                scene.render(time).close()
                time += 16_666_667L
            }
            Snapshot.sendApplyNotifications()
            scene.render(time).use { image ->
                val data = checkNotNull(image.encodeToData(EncodedImageFormat.PNG))
                data.use { bytes ->
                    assertTrue(bytes.size > 1024, "Rendered screenshot should not be empty")
                    if (outFile != null) {
                        outFile.parentFile?.mkdirs()
                        outFile.writeBytes(bytes.bytes)
                    }
                }
            }
        } finally {
            scene.close()
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun captureSpeedtestScreenshotsWhenRequested() {
        val dir = System.getenv("YUMI_CAPTURE_DIR")?.takeIf { it.isNotBlank() }?.let(::File)

        // 1. Dark RU Idle (1200x800, connected VPN)
        renderSceneToPng(
            width = 1200,
            height = 800,
            theme = ThemeMode.Dark,
            language = AppLanguage.Russian,
            outFile = dir?.let { File(it, "speedtest-dark-ru-idle.png") },
            connected = true,
        ) { SpeedTestState() }

        if (dir != null) {
            // 2. Dark RU Running Download (1200x800, live waveform & progress)
            renderSceneToPng(
                width = 1200,
                height = 800,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                outFile = File(dir, "speedtest-dark-ru-running.png"),
                connected = true,
            ) { node ->
                val liveSeries = sampleDownloadSeries().take(14)
                SpeedTestState(
                    phase = SpeedPhase.Download,
                    liveBytesPerSecond = liveSeries.last(), // ~319 Mbps
                    phaseProgress = 0.64f,
                    latencyMillis = 34,
                    jitterMillis = 4,
                    throughTunnel = true,
                    serverName = node?.name,
                    series = liveSeries,
                )
            }

            // 3. Dark RU Completed (1200x800, full dual profile + peak/avg + copy controls)
            renderSceneToPng(
                width = 1200,
                height = 800,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                outFile = File(dir, "speedtest-dark-ru-completed.png"),
                connected = true,
            ) { node ->
                SpeedTestState(
                    phase = SpeedPhase.Done,
                    phaseProgress = 1f,
                    downloadBytesPerSecond = 39_100_000L, // 313 Mbps
                    uploadBytesPerSecond = 18_600_000L, // 149 Mbps
                    latencyMillis = 34,
                    jitterMillis = 4,
                    throughTunnel = true,
                    serverName = node?.name,
                    downloadSeries = sampleDownloadSeries(),
                    uploadSeries = sampleUploadSeries(),
                )
            }

            // 4. Dark RU Error state (1200x800, graceful error card with partial download)
            renderSceneToPng(
                width = 1200,
                height = 800,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                outFile = File(dir, "speedtest-dark-ru-error.png"),
                connected = true,
            ) { node ->
                SpeedTestState(
                    phase = SpeedPhase.Failed,
                    latencyMillis = 52,
                    jitterMillis = 9,
                    downloadBytesPerSecond = 23_400_000L, // 187 Mbps
                    throughTunnel = true,
                    serverName = node?.name,
                    message = "Сервер замера разорвал соединение во время фазы отдачи",
                    downloadSeries = sampleDownloadSeries(0.6),
                )
            }

            // 5. Light RU Completed (1200x800, high-contrast light glass check)
            renderSceneToPng(
                width = 1200,
                height = 800,
                theme = ThemeMode.Light,
                language = AppLanguage.Russian,
                outFile = File(dir, "speedtest-light-ru-completed.png"),
                connected = true,
            ) { node ->
                SpeedTestState(
                    phase = SpeedPhase.Done,
                    phaseProgress = 1f,
                    downloadBytesPerSecond = 39_100_000L,
                    uploadBytesPerSecond = 18_600_000L,
                    latencyMillis = 34,
                    jitterMillis = 4,
                    throughTunnel = true,
                    serverName = node?.name,
                    downloadSeries = sampleDownloadSeries(),
                    uploadSeries = sampleUploadSeries(),
                )
            }

            // 6. Compact 680x600 Dark RU Completed
            renderSceneToPng(
                width = 680,
                height = 600,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                outFile = File(dir, "speedtest-compact-680x600.png"),
                connected = true,
            ) { node ->
                SpeedTestState(
                    phase = SpeedPhase.Done,
                    phaseProgress = 1f,
                    downloadBytesPerSecond = 39_100_000L,
                    uploadBytesPerSecond = 18_600_000L,
                    latencyMillis = 34,
                    jitterMillis = 4,
                    throughTunnel = true,
                    serverName = node?.name,
                    downloadSeries = sampleDownloadSeries(),
                    uploadSeries = sampleUploadSeries(),
                )
            }

            // 7. Narrow 860x720 Dark RU Running Upload
            renderSceneToPng(
                width = 860,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                outFile = File(dir, "speedtest-narrow-860x720.png"),
                connected = true,
            ) { node ->
                val upLive = sampleUploadSeries().take(11)
                SpeedTestState(
                    phase = SpeedPhase.Upload,
                    liveBytesPerSecond = upLive.last(),
                    phaseProgress = 0.58f,
                    downloadBytesPerSecond = 39_100_000L,
                    latencyMillis = 34,
                    jitterMillis = 4,
                    throughTunnel = true,
                    serverName = node?.name,
                    downloadSeries = sampleDownloadSeries(),
                    series = upLive,
                )
            }

            // 8. Dark EN Completed (1200x800, Direct internet gigabit 620 Mbps dynamic 1000+ scale!)
            renderSceneToPng(
                width = 1200,
                height = 800,
                theme = ThemeMode.Dark,
                language = AppLanguage.English,
                outFile = File(dir, "speedtest-dark-en-completed.png"),
                connected = false,
                serverName = "🇩🇪 Germany · Frankfurt",
            ) {
                SpeedTestState(
                    phase = SpeedPhase.Done,
                    phaseProgress = 1f,
                    downloadBytesPerSecond = 77_500_000L, // 620 Mbps -> triggers dynamic 1000+ scale!
                    uploadBytesPerSecond = 52_000_000L, // 416 Mbps
                    latencyMillis = 12,
                    jitterMillis = 2,
                    throughTunnel = false,
                    serverName = null,
                    downloadSeries = sampleDownloadSeries(1.92),
                    uploadSeries = sampleUploadSeries(2.75),
                )
            }
        }
    }
}
