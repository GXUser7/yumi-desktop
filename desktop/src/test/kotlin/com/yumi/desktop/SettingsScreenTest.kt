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
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.SettingsMode
import com.mydrop.vpn.core.model.Subscription
import com.mydrop.vpn.core.model.identified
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

                // Periodic auto-update and update-on-start toggles stay independent in Advanced mode.
                onNodeWithTag("settings-auto-update-on-start-switch").performScrollTo().performClick()
                waitUntil { model.settings.value.subscriptionUpdateOnStart }
                assertFalse(model.settings.value.subscriptionAutoUpdate)
                assertTrue(model.settings.value.subscriptionUpdateOnStart)
                onNodeWithTag("settings-auto-update-switch").performScrollTo().performClick()
                waitUntil { model.settings.value.subscriptionAutoUpdate }
                onNodeWithTag("settings-auto-update-switch").performScrollTo().performClick()
                waitUntil { !model.settings.value.subscriptionAutoUpdate }
                assertTrue(model.settings.value.subscriptionUpdateOnStart, "Disabling periodic auto-update must not turn off update-on-start")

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

    @Test fun failoverPickerShowsEmptySearchAndHiddenDisabledSubscriptionCount() {
        val dir = Files.createTempDirectory("yumi-settings-failover-picker-test-").toFile()
        seedDemo(dir)
        val model = DesktopModel(DemoBackend(), dir)
        val hiddenSub = Subscription("sub-hidden", "Hidden Sub", "https://example.com/hidden", enabled = false)
        val hiddenNode = ProxyNode(
            id = "",
            name = "Hidden Node",
            server = "198.51.100.99",
            port = 443,
            settings = ProxySettings.Vless("11111111-2222-3333-4444-555555555599"),
            subscriptionId = hiddenSub.id,
        ).identified()
        model.profiles.addSubscription(hiddenSub)
        model.profiles.addNodes(listOf(hiddenNode))
        model.settings.update {
            it.copy(
                language = AppLanguage.Russian,
                autoFailover = true,
                failoverNodeIds = setOf(hiddenNode.id),
            )
        }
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

                onNodeWithTag("settings-failover-servers-row").performScrollTo().performClick()
                onNodeWithTag("failover-servers-dialog").assertIsDisplayed()

                val expectedHiddenSummary = model.strings.get(R.string.settings_failover_picker_summary_hidden, 0, 1)
                onNodeWithTag("failover-servers-summary").assertTextEquals(expectedHiddenSummary)

                // Typing a non-matching query shows the empty-search message instead of a blank box.
                onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("failover-servers-search")))
                    .performTextInput("zzzz-no-match")
                onNodeWithTag("failover-servers-empty-search").assertIsDisplayed()
                onNodeWithText(model.strings.get(R.string.servers_empty_filtered)).assertIsDisplayed()
            }
        } finally {
            runBlocking { model.close() }
            dir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Test fun settingsTooltipPlacementNeverOverlapsAnchor() {
        var belowProvider: PopupPositionProvider? = null
        var aboveProvider: PopupPositionProvider? = null
        runComposeUiTest {
            setContent {
                belowProvider = SettingsTooltipPlacement.positionProvider(Offset.Zero)
                aboveProvider = SettingsTooltipAbovePlacement.positionProvider(Offset.Zero)
            }
            val anchor = IntRect(left = 200, top = 100, right = 360, bottom = 148)
            val popupSize = IntSize(260, 44)
            val belowPos = checkNotNull(belowProvider).calculatePosition(
                anchorBounds = anchor,
                windowSize = IntSize(1200, 800),
                layoutDirection = LayoutDirection.Ltr,
                popupContentSize = popupSize,
            )
            assertTrue(
                belowPos.y >= anchor.bottom + 6,
                "Below tooltip top (${belowPos.y}) must sit strictly below anchor bottom (${anchor.bottom}) + 6px gap",
            )

            val abovePos = checkNotNull(aboveProvider).calculatePosition(
                anchorBounds = anchor,
                windowSize = IntSize(1200, 800),
                layoutDirection = LayoutDirection.Ltr,
                popupContentSize = popupSize,
            )
            assertTrue(
                abovePos.y + popupSize.height <= anchor.top - 6,
                "Above tooltip bottom (${abovePos.y + popupSize.height}) must sit strictly above anchor top (${anchor.top}) - 6px gap",
            )
        }
    }
}
