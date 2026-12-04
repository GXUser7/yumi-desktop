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
import com.yumi.desktop.model.NetworkAdapter
import com.yumi.desktop.model.Palette
import com.yumi.desktop.model.ServiceStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

@Suppress("DEPRECATION")
class SettingsScreenshotsTest {

    private fun renderSettingsToPng(
        width: Int,
        height: Int,
        theme: ThemeMode,
        language: AppLanguage,
        mode: SettingsMode,
        outFile: File?,
        initialScrollPx: Int = 0,
        configure: (DesktopModel) -> Unit = {},
    ) {
        val directory = Files.createTempDirectory("yumi-settings-shot-").toFile()
        seedDemo(directory)
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update {
            it.copy(
                themeMode = theme,
                language = language,
                settingsMode = mode,
                autoSelectFastest = true,
                autoFailover = true,
                returnHome = true,
                subscriptionAutoUpdate = true,
                subscriptionUpdateOnStart = true,
                showRecommendedBadges = true,
            )
        }
        model.desktop.update {
            it.copy(
                palette = Palette.Glacier,
                killSwitch = true,
                minimizeToTrayOnClose = true,
                liveBackdrop = false,
            )
        }
        model.adapters.value = listOf(
            NetworkAdapter("Ethernet", "192.168.1.42", default = true),
            NetworkAdapter("Wi-Fi", "192.168.1.88", default = false),
        )
        model.status.value = ServiceStatus(
            state = "connected",
            nodeId = model.profiles.nodes.firstOrNull()?.id,
            connectedAt = System.currentTimeMillis() - 600_000L,
            geoReady = true,
            geoBytes = 23_800_000L,
        )
        configure(model)

        val scene = ImageComposeScene(width = width, height = height, density = Density(1f)) {
            CompositionLocalProvider(
                LocalAnimationsActive provides true,
                LocalBackdropDispatcher provides Dispatchers.Unconfined,
                LocalInitialSettingsScroll provides initialScrollPx,
            ) {
                Box(Modifier.requiredSize(width.dp, height.dp)) {
                    YumiApp(model, Page.Settings)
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

    @Test fun captureSettingsScreenshotsWhenRequested() {
        val dir = System.getenv("YUMI_CAPTURE_DIR")?.takeIf { it.isNotBlank() }?.let(::File)
        val stage = System.getenv("YUMI_CAPTURE_STAGE")?.takeIf { it.isNotBlank() } ?: "check"

        renderSettingsToPng(
            width = 1200,
            height = 800,
            theme = ThemeMode.Dark,
            language = AppLanguage.Russian,
            mode = SettingsMode.Advanced,
            outFile = dir?.let { File(it, "settings-$stage-dark-ru-advanced.png") },
        )

        if (stage == "after" && dir != null) {
            renderSettingsToPng(
                width = 1200,
                height = 800,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                mode = SettingsMode.Advanced,
                outFile = File(dir, "settings-$stage-dark-ru-advanced-lower.png"),
                initialScrollPx = 1050,
            )
            renderSettingsToPng(
                width = 1200,
                height = 800,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                mode = SettingsMode.Advanced,
                outFile = File(dir, "settings-$stage-dark-ru-failover.png"),
                initialScrollPx = 1650,
            )
            renderSettingsToPng(
                width = 1200,
                height = 800,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                mode = SettingsMode.Simple,
                outFile = File(dir, "settings-$stage-dark-ru-simple.png"),
            )
            renderSettingsToPng(
                width = 1200,
                height = 800,
                theme = ThemeMode.Light,
                language = AppLanguage.Russian,
                mode = SettingsMode.Advanced,
                outFile = File(dir, "settings-$stage-light-ru-advanced.png"),
            )
            renderSettingsToPng(
                width = 680,
                height = 600,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                mode = SettingsMode.Advanced,
                outFile = File(dir, "settings-$stage-compact-680x600.png"),
            )
            renderSettingsToPng(
                width = 860,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                mode = SettingsMode.Advanced,
                outFile = File(dir, "settings-$stage-narrow-860x720.png"),
            )
            renderSettingsToPng(
                width = 1200,
                height = 800,
                theme = ThemeMode.Dark,
                language = AppLanguage.English,
                mode = SettingsMode.Advanced,
                outFile = File(dir, "settings-$stage-dark-en-advanced.png"),
            )
        }
    }
}
