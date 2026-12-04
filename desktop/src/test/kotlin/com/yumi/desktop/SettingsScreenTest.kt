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
import androidx.compose.ui.window.PopupPositionProvider
import com.mydrop.vpn.core.model.AppLanguage
import com.mydrop.vpn.core.model.SettingsMode
import com.mydrop.vpn.shared.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SettingsScreenTest {

    @Test fun issue5ControlsWorkInAdvancedAndSimpleModesAndPersist() {
        val dir = Files.createTempDirectory("yumi-settings-ui-test-").toFile()
        seedDemo(dir)
        val model = DesktopModel(DemoBackend(), dir)
        model.settings.update { it.copy(language = AppLanguage.Russian) }
        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(1200.dp, 800.dp)) {
                            YumiApp(model, Page.Settings)
                        }
                    }
                }

                // Default mode is Under the hood («Под капотом»).
                assertEquals(SettingsMode.Advanced, model.settings.value.settingsMode)
                onNodeWithTag("settings-mode-panel").assertIsDisplayed()
                onNodeWithTag("settings-mode-advanced").assertIsSelected()

                // Toggle "Pick the fastest server".
                onNodeWithTag("settings-fastest-switch").performScrollTo().performClick()
                waitUntil { model.settings.value.autoSelectFastest }
                assertTrue(model.settings.value.autoSelectFastest)

                // Toggle Window close (×) action to Quit application and back.
                assertTrue(model.desktop.value.minimizeToTrayOnClose)
                onNodeWithTag("settings-close-quit").performScrollTo().performClick()
                waitUntil { !model.desktop.value.minimizeToTrayOnClose }
                onNodeWithTag("settings-close-quit").assertIsSelected()
                onNodeWithText(model.strings.get(R.string.settings_close_action_quit_hint))
                    .performScrollTo()
                    .assertIsDisplayed()

                onNodeWithTag("settings-close-tray").performScrollTo().performClick()
                waitUntil { model.desktop.value.minimizeToTrayOnClose }
                onNodeWithTag("settings-close-tray").assertIsSelected()

                // Toggle Server replacement (Failover) ON -> reveals DependentGroup (failover servers + return home).
                onNodeWithTag("settings-failover-switch").performScrollTo().performClick()
                waitUntil { model.settings.value.autoFailover }
                onNodeWithTag("settings-failover-group").performScrollTo().assertIsDisplayed()
                onNodeWithTag("settings-return-home-switch").performScrollTo().assertIsDisplayed()

                // Open Failover Servers picker dialog, pick first node, save.
                onNodeWithTag("settings-failover-servers-row").performScrollTo().performClick()
                onNodeWithTag("failover-servers-dialog").assertIsDisplayed()
                val firstServer = model.profiles.nodes.first()
                onNodeWithText(firstServer.name).performClick()
                onNodeWithText(model.strings.get(R.string.settings_failover_picker_done)).performClick()
                waitUntil { firstServer.id in model.settings.value.failoverNodeIds }

                // Switch to Easy («Налегке») mode and verify key controls remain accessible.
                onNodeWithTag("settings-mode-simple").performScrollTo().performClick()
                waitUntil { model.settings.value.settingsMode == SettingsMode.Simple }
                onNodeWithTag("settings-simple-vpn-panel").performScrollTo().assertIsDisplayed()
                onNodeWithTag("settings-simple-auto-panel").performScrollTo().assertIsDisplayed()
                onNodeWithTag("settings-simple-more").performScrollTo().assertIsDisplayed()

                // Clicking "Need more control?" returns cleanly to Under the hood.
                onNodeWithTag("settings-simple-more").performClick()
                waitUntil { model.settings.value.settingsMode == SettingsMode.Advanced }
            }
        } finally {
            runBlocking { model.close() }
            dir.deleteRecursively()
        }
    }

    @Test fun settingsScreenRendersCleanlyAtCompactAndNarrowWindowSizes() {
        for ((w, h) in listOf(680 to 600, 860 to 720)) {
            val dir = Files.createTempDirectory("yumi-settings-size-test-").toFile()
            seedDemo(dir)
            val model = DesktopModel(DemoBackend(), dir)
            model.settings.update { it.copy(language = AppLanguage.Russian, autoFailover = true) }
            try {
                runComposeUiTest {
                    setContent {
                        CompositionLocalProvider(
                            LocalAnimationsActive provides false,
                            LocalBackdropDispatcher provides Dispatchers.Unconfined,
                        ) {
                            Box(Modifier.requiredSize(w.dp, h.dp)) {
                                YumiApp(model, Page.Settings)
                            }
                        }
                    }
                    onNodeWithTag("page-header").assertIsDisplayed()
                    onNodeWithTag("settings-mode-panel").assertIsDisplayed()
                    onNodeWithTag("settings-appearance-panel").performScrollTo().assertIsDisplayed()
                    onNodeWithTag("settings-behavior-panel").performScrollTo().assertIsDisplayed()
                    onNodeWithTag("settings-failover-panel").performScrollTo().assertIsDisplayed()
                    onNodeWithTag("settings-diagnostics-panel").performScrollTo().assertIsDisplayed()
                }
            } finally {
                runBlocking { model.close() }
                dir.deleteRecursively()
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Test fun settingsTooltipPlacementNeverOverlapsAnchor() {
        var provider: PopupPositionProvider? = null
        runComposeUiTest {
            setContent {
                provider = SettingsTooltipPlacement.positionProvider(Offset.Zero)
            }
            val pos = checkNotNull(provider).calculatePosition(
                anchorBounds = IntRect(left = 200, top = 100, right = 360, bottom = 148),
                windowSize = IntSize(1200, 800),
                layoutDirection = LayoutDirection.Ltr,
                popupContentSize = IntSize(260, 44),
            )
            assertTrue(
                pos.y >= 148 + 6,
                "Tooltip top (${pos.y}) must sit strictly below anchor bottom (148) + 6px gap, never overlapping",
            )
        }
    }
}
