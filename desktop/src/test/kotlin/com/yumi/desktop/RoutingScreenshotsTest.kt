package com.yumi.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.model.AppLanguage
import com.mydrop.vpn.core.model.CustomRules
import com.mydrop.vpn.core.model.ThemeMode
import com.yumi.desktop.model.Palette
import com.yumi.desktop.model.SplitMode
import com.yumi.desktop.platform.DesktopApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

@Suppress("DEPRECATION")
class RoutingScreenshotsTest {

    private fun renderSceneToPng(
        width: Int,
        height: Int,
        theme: ThemeMode,
        language: AppLanguage,
        outFile: File?,
        initialTab: SitesPanelTab = SitesPanelTab.ModeSites,
        configure: (DesktopModel) -> Unit = {},
    ) {
        val directory = Files.createTempDirectory("yumi-routing-shot-").toFile()
        seedDemo(directory)
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update {
            it.copy(
                themeMode = theme,
                language = language,
                bypassLan = true,
                providerRouting = true,
                blockQuic = true,
                blockAds = true,
                customRules = CustomRules(
                    proxy = listOf("domain:youtube.com", "geosite:openai", "domain:openai.com"),
                    direct = listOf("geosite:category-ru", "198.51.100.0/24"),
                    block = listOf("geosite:category-ads-all"),
                ),
            )
        }
        model.desktop.update {
            it.withSplitMode(SplitMode.ExceptSelected)
                .updateActiveRules { r ->
                    r.copy(
                        applications = listOf("Telegram.exe", "chrome.exe", "Discord.exe"),
                        applicationsEnabled = true,
                        domains = listOf("example.ru", "habr.com"),
                        networks = listOf("203.0.113.0/24"),
                        sitesEnabled = true,
                    )
                }
                .copy(
                    palette = Palette.Glacier,
                    bypassRussia = true,
                    liveBackdrop = false,
                )
        }
        model.knownApps.value = listOf(
            DesktopApp("Telegram.exe", "Telegram", null, running = true),
            DesktopApp("chrome.exe", "Google Chrome", null, running = true),
            DesktopApp("Discord.exe", "Discord", null, running = false),
            DesktopApp("steam.exe", "Steam", null, running = true),
            DesktopApp("spotify.exe", "Spotify", null, running = false),
        )
        configure(model)
        // Wait briefly for initial DemoBackend status poll to populate geoReady=true
        val deadline = System.currentTimeMillis() + 3000
        while (!model.status.value.geoReady && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        val scene = ImageComposeScene(width = width, height = height, density = Density(1f)) {
            CompositionLocalProvider(
                LocalAnimationsActive provides true,
                LocalBackdropDispatcher provides Dispatchers.Unconfined,
                LocalInitialRoutingTab provides initialTab,
            ) {
                Box(Modifier.requiredSize(width.dp, height.dp)) {
                    YumiApp(model, Page.Routing)
                }
            }
        }
        try {
            var time = 0L
            repeat(12) {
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

    @Test fun captureRoutingScreenshotsWhenRequested() {
        val dir = System.getenv("YUMI_CAPTURE_DIR")?.takeIf { it.isNotBlank() }?.let(::File)
        val stage = System.getenv("YUMI_CAPTURE_STAGE")?.takeIf { it.isNotBlank() } ?: "check"

        renderSceneToPng(
            width = 1080,
            height = 720,
            theme = ThemeMode.Dark,
            language = AppLanguage.Russian,
            outFile = dir?.let { File(it, "routing-$stage-dark.png") },
        )

        if (stage == "after" && dir != null) {
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                outFile = File(dir, "routing-$stage-dark-custom.png"),
                initialTab = SitesPanelTab.CustomRules,
            )
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Light,
                language = AppLanguage.Russian,
                outFile = File(dir, "routing-$stage-light.png"),
                initialTab = SitesPanelTab.ModeSites,
            )
            renderSceneToPng(
                width = 680,
                height = 600,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                outFile = File(dir, "routing-$stage-compact.png"),
                initialTab = SitesPanelTab.ModeSites,
            )
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.English,
                outFile = File(dir, "routing-$stage-dark-en.png"),
                initialTab = SitesPanelTab.CustomRules,
            )
        }
    }
}
