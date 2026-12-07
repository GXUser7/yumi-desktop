package com.yumi.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.model.AppLanguage
import com.mydrop.vpn.core.model.ThemeMode
import com.yumi.desktop.model.ConnectRequestFactory
import com.yumi.desktop.model.SplitMode
import com.yumi.desktop.platform.DesktopApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class RoutingScreenTest {

    @Test fun ruleParserClassifiesBatchEditsAndBulkListsCleanly() {
        assertEquals(SiteRule.Domain("example.com"), RoutingRuleParser.parseSingle(" *.Example.COM. "))
        assertEquals(SiteRule.Network("1.1.1.1"), RoutingRuleParser.parseSingle("1.1.1.1"))
        assertEquals(SiteRule.Network("203.0.113.0/24"), RoutingRuleParser.parseSingle("203.0.113.0/24"))
        assertEquals(SiteRule.Network("10.0.0.0/8"), RoutingRuleParser.parseSingle(" 10.0.0.0 / 08 "))
        assertEquals(SiteRule.Network("2001:db8::1/64"), RoutingRuleParser.parseSingle("[2001:db8::1]/64"))
        assertNull(RoutingRuleParser.parseSingle("https://example.com/path"))
        assertNull(RoutingRuleParser.parseSingle("192.0.2.1/33"))

        val batch = RoutingRuleParser.parseBatch(
            "example.com, *.habr.com\n10.0.0.0 / 24\n1.1.1.1; https://bad/url; example.com",
            existingDomains = listOf("existing.org"),
            existingNetworks = listOf("1.1.1.1"),
        )
        assertEquals(listOf("existing.org", "example.com", "habr.com"), batch.nextDomains)
        assertEquals(listOf("1.1.1.1", "10.0.0.0/24"), batch.nextNetworks)
        assertEquals(3, batch.addedCount)
        assertEquals(listOf("1.1.1.1", "example.com"), batch.duplicates)
        assertEquals(listOf("https://bad/url"), batch.invalidTokens)

        // Inline edit across domain -> network
        val crossKind = RoutingRuleParser.replace(
            SiteRule.Domain("example.com"),
            "198.51.100.0/24",
            existingDomains = listOf("example.com", "habr.com"),
            existingNetworks = listOf("1.1.1.1"),
        )
        assertTrue(crossKind is SiteEditResult.Success)
        assertEquals(listOf("habr.com"), crossKind.nextDomains)
        assertEquals(listOf("1.1.1.1", "198.51.100.0/24"), crossKind.nextNetworks)

        // Duplicate edit rejected
        val dupEdit = RoutingRuleParser.replace(
            SiteRule.Domain("example.com"),
            "habr.com",
            existingDomains = listOf("example.com", "habr.com"),
            existingNetworks = emptyList(),
        )
        assertEquals(SiteEditResult.Duplicate("habr.com"), dupEdit)

        // Bulk edit reports exact offending line number
        val bulkError = RoutingRuleParser.parseBulk("example.com\n\n192.0.2.1/99\nhabr.com")
        assertEquals(BulkSitesResult.Error(lineNumber = 3, token = "192.0.2.1/99"), bulkError)

        val bulkOk = RoutingRuleParser.parseBulk("*.Example.COM\n203.0.113.0/24\nexample.com")
        assertEquals(BulkSitesResult.Success(listOf("example.com"), listOf("203.0.113.0/24")), bulkOk)
    }

    @Test fun wideRoutingScreenSupportsModeSwitchQuickAddEditFilterAndRemove() {
        val directory = Files.createTempDirectory("yumi-routing-screen-").toFile()
        seedDemo(directory)
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update { it.copy(language = AppLanguage.English, themeMode = ThemeMode.Dark, bypassLan = true) }
        model.desktop.update {
            it.copy(
                splitMode = SplitMode.ExceptSelected,
                applications = listOf("Telegram.exe", "chrome.exe"),
                domains = listOf("example.ru"),
                networks = listOf("203.0.113.0/24"),
                bypassRussia = true,
            )
        }
        model.knownApps.value = listOf(
            DesktopApp("Telegram.exe", "Telegram", null, running = true),
            DesktopApp("chrome.exe", "Google Chrome", null, running = false),
        )
        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalAnimationsActive provides false, LocalBackdropDispatcher provides Dispatchers.Unconfined) {
                        Box(Modifier.requiredSize(1080.dp, 720.dp)) { YumiApp(model, Page.Routing) }
                    }
                }
                // Everything is visible immediately without full-page scrolling
                onNodeWithTag("page-header").assertIsDisplayed()
                onNodeWithTag("routing-summary-pill").assertIsDisplayed()
                onNodeWithTag("routing-mode-except").assertIsSelected()
                onNodeWithTag("routing-lan-switch").assertIsDisplayed().assertIsOn()
                onNodeWithTag("routing-russia-switch").assertIsDisplayed().assertIsOn()
                onNodeWithTag("routing-apps-switch").assertIsDisplayed().assertIsOn()
                onNodeWithTag("routing-sites-switch").assertIsDisplayed().assertIsOn()
                // Calm M3E: running app state renders inline in flat muted subtitle (no dot, no pill)
                onNodeWithTag("routing-app-telegram.exe").assert(hasAnyDescendant(hasText("Telegram.exe · running")))

                // Switch routing mode — OnlySelected starts with its own clean list while ExceptSelected keeps its saved rules.
                onNodeWithTag("routing-mode-only").performClick()
                waitUntil { model.desktop.value.splitMode == SplitMode.OnlySelected }
                onNodeWithTag("routing-mode-only").assertIsSelected()
                onNodeWithTag("routing-app-telegram.exe").assertDoesNotExist()
                onNodeWithTag("routing-site-example.ru").assertDoesNotExist()

                fun textField(tag: String) = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)))

                // Invalid quick-add shows inline error without modifying settings
                textField("routing-site-input").performTextInput("https://bad/url")
                onNodeWithTag("routing-site-add").performClick()
                onNodeWithTag("routing-site-error").assertIsDisplayed()
                assertEquals(emptyList(), model.desktop.value.domains)

                // Batch paste of domain + IP commits both immediately
                textField("routing-site-input").performTextReplacement("habr.com, 198.51.100.7")
                onNodeWithTag("routing-site-add").performClick()
                waitUntil { "habr.com" in model.desktop.value.domains && "198.51.100.7" in model.desktop.value.networks }
                onNodeWithTag("routing-site-error").assertDoesNotExist()

                // Filter to IP/CIDR only (M3 Filter Chips)
                onNodeWithTag("routing-sites-filter-all").assertIsSelected()
                onNodeWithTag("routing-sites-filter-networks").performClick()
                onNodeWithTag("routing-sites-filter-networks").assertIsSelected()
                onNodeWithTag("routing-site-habr.com").assertDoesNotExist()
                onNodeWithTag("routing-site-198.51.100.7").performScrollTo().assertIsDisplayed()

                // Inline edit a network rule
                onNodeWithTag("routing-site-edit-198.51.100.7").performClick()
                textField("routing-site-edit-input").performTextReplacement("198.51.100.0/24")
                onNodeWithTag("routing-site-edit-save").performClick()
                waitUntil { "198.51.100.0/24" in model.desktop.value.networks && "198.51.100.7" !in model.desktop.value.networks }

                // Remove rule
                onNodeWithTag("routing-site-remove-198.51.100.0/24").performClick()
                waitUntil { "198.51.100.0/24" !in model.desktop.value.networks }

                // Quick filter + quick process add in Apps panel
                textField("routing-apps-search").performTextInput("discord")
                onNodeWithTag("routing-apps-quick-add").assertIsDisplayed().performClick()
                waitUntil { model.desktop.value.applications.any { it.startsWith("discord", ignoreCase = true) } }

                // Bulk edit dialog validates line-by-line and saves clean updates
                onNodeWithTag("routing-sites-bulk").performClick()
                textField("routing-sites-bulk-input").assertIsDisplayed().performTextReplacement("good.example\nhttps://bad/line")
                onNodeWithTag("routing-sites-bulk-save").performClick()
                onNodeWithTag("routing-sites-bulk-error").assertIsDisplayed()
                textField("routing-sites-bulk-input").performTextReplacement("good.example\n192.0.2.0/24")
                onNodeWithTag("routing-sites-bulk-save").performClick()
                waitUntil { model.desktop.value.domains == listOf("good.example") && model.desktop.value.networks == listOf("192.0.2.0/24") }

                // Switching back to ExceptSelected restores its saved apps and sites without losing OnlySelected's list.
                onNodeWithTag("routing-mode-except").performClick()
                waitUntil { model.desktop.value.splitMode == SplitMode.ExceptSelected }
                assertEquals(listOf("Telegram.exe", "chrome.exe"), model.desktop.value.applications)
                assertEquals(listOf("example.ru"), model.desktop.value.domains)
                assertEquals(listOf("203.0.113.0/24"), model.desktop.value.networks)
                onNodeWithTag("routing-app-telegram.exe").performScrollTo().assertIsDisplayed()
                onNodeWithTag("routing-site-example.ru").performScrollTo().assertIsDisplayed()
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun switchingModesPreservesIndependentListsTogglesAndResetsTransientState() {
        val directory = Files.createTempDirectory("yumi-routing-modes-").toFile()
        seedDemo(directory)
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update { it.copy(language = AppLanguage.English, themeMode = ThemeMode.Dark, bypassLan = true) }
        model.desktop.update {
            it.updateActiveRules { r ->
                r.copy(
                    applications = listOf("Telegram.exe"),
                    applicationsEnabled = true,
                    domains = listOf("example.ru"),
                    networks = listOf("203.0.113.0/24"),
                    sitesEnabled = true,
                )
            }
        }
        model.knownApps.value = listOf(
            DesktopApp("Telegram.exe", "Telegram", null, running = true),
            DesktopApp("discord.exe", "Discord", null, running = false),
        )
        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalAnimationsActive provides false, LocalBackdropDispatcher provides Dispatchers.Unconfined) {
                        Box(Modifier.requiredSize(1080.dp, 720.dp)) { YumiApp(model, Page.Routing) }
                    }
                }
                fun textField(tag: String) = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)))

                // Pause applications in ExceptSelected and create transient error + inline-edit + filter states.
                onNodeWithTag("routing-apps-switch").performClick()
                waitUntil { !model.desktop.value.applicationsEnabled }
                onNodeWithTag("routing-apps-switch").assertIsOff()

                textField("routing-apps-search").performTextInput("tele")
                textField("routing-site-input").performTextInput("https://invalid/entry")
                onNodeWithTag("routing-site-add").performClick()
                onNodeWithTag("routing-site-error").assertIsDisplayed()
                onNodeWithTag("routing-site-edit-example.ru").performClick()
                onNodeWithTag("routing-site-editing-example.ru").assertIsDisplayed()

                // Switch to OnlySelected: transient errors/edits clear immediately, toggles default to on, and ExceptSelected count stays visible.
                onNodeWithTag("routing-mode-only").performClick()
                waitUntil { model.desktop.value.splitMode == SplitMode.OnlySelected }
                onNodeWithTag("routing-mode-only").assertIsSelected()
                onNodeWithTag("routing-mode-except-count", useUnmergedTree = true).assertTextEquals("3")
                onNodeWithTag("routing-apps-switch").assertIsOn()
                onNodeWithTag("routing-sites-switch").assertIsOn()
                onNodeWithTag("routing-site-error").assertDoesNotExist()
                onNodeWithTag("routing-site-editing-example.ru").assertDoesNotExist()
                onNodeWithTag("routing-app-telegram.exe").assertDoesNotExist()
                onNodeWithTag("routing-site-example.ru").assertDoesNotExist()

                // Add rules in OnlySelected and pause sites there independently.
                textField("routing-apps-search").performTextInput("discord")
                onNodeWithTag("routing-apps-quick-add").assertIsDisplayed().performClick()
                waitUntil { model.desktop.value.applications.any { it.startsWith("discord", ignoreCase = true) } }

                textField("routing-site-input").performTextInput("youtube.com")
                onNodeWithTag("routing-site-add").performClick()
                waitUntil { model.desktop.value.domains == listOf("youtube.com") }

                onNodeWithTag("routing-sites-switch").performClick()
                waitUntil { !model.desktop.value.sitesEnabled }
                onNodeWithTag("routing-sites-switch").assertIsOff()

                val onlyOptions = ConnectRequestFactory.options(model.settings.value, model.desktop.value)
                assertEquals(SplitMode.OnlySelected, onlyOptions.splitMode)
                assertTrue(onlyOptions.applications.any { it.startsWith("discord", ignoreCase = true) })
                assertEquals(emptyList(), onlyOptions.domains)
                assertEquals(emptyList(), onlyOptions.networks)

                // Switch back to ExceptSelected: restores its own lists and paused-apps toggle, shows OnlySelected saved count.
                onNodeWithTag("routing-mode-except").performClick()
                waitUntil { model.desktop.value.splitMode == SplitMode.ExceptSelected }
                onNodeWithTag("routing-mode-except").assertIsSelected()
                onNodeWithTag("routing-mode-only-count", useUnmergedTree = true).assertTextEquals("2")
                onNodeWithTag("routing-apps-switch").assertIsOff()
                onNodeWithTag("routing-sites-switch").assertIsOn()
                onNodeWithTag("routing-app-telegram.exe").performScrollTo().assertIsDisplayed()
                onNodeWithTag("routing-site-example.ru").performScrollTo().assertIsDisplayed()
                onNodeWithTag("routing-site-youtube.com").assertDoesNotExist()

                val exceptOptions = ConnectRequestFactory.options(model.settings.value, model.desktop.value)
                assertEquals(SplitMode.ExceptSelected, exceptOptions.splitMode)
                assertEquals(emptyList(), exceptOptions.applications)
                assertEquals(listOf("example.ru"), exceptOptions.domains)
                assertEquals(listOf("203.0.113.0/24"), exceptOptions.networks)

                // Switch back to OnlySelected again to verify round-trip UI restoration.
                onNodeWithTag("routing-mode-only").performClick()
                waitUntil { model.desktop.value.splitMode == SplitMode.OnlySelected }
                onNodeWithTag("routing-apps-switch").assertIsOn()
                onNodeWithTag("routing-sites-switch").assertIsOff()
                onNodeWithTag("routing-site-youtube.com").performScrollTo().assertIsDisplayed()
                onNodeWithTag("routing-site-example.ru").assertDoesNotExist()
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun compactAndNarrowLayoutsRenderWithoutNestedScrollErrors() {
        val directory = Files.createTempDirectory("yumi-routing-compact-").toFile()
        seedDemo(directory)
        val model = DesktopModel(DemoBackend(), directory)
        model.desktop.update {
            it.copy(
                applications = listOf("Telegram.exe", "chrome.exe", "Discord.exe"),
                domains = listOf("example.ru", "habr.com"),
                networks = listOf("203.0.113.0/24"),
            )
        }
        try {
            for ((width, height) in listOf(680.dp to 600.dp, 860.dp to 720.dp)) {
                runComposeUiTest {
                    setContent {
                        CompositionLocalProvider(LocalAnimationsActive provides false, LocalBackdropDispatcher provides Dispatchers.Unconfined) {
                            Box(Modifier.requiredSize(width, height)) { YumiApp(model, Page.Routing) }
                        }
                    }
                    onNodeWithTag("page-header").assertIsDisplayed()
                    onNodeWithTag("routing-mode-except").assertIsDisplayed()
                    onNodeWithTag("routing-apps-switch").performScrollTo().assertIsDisplayed()
                    onNodeWithTag("routing-app-telegram.exe").performScrollTo().assertIsDisplayed()
                    onNodeWithTag("routing-sites-switch").performScrollTo().assertIsDisplayed()
                    onNodeWithTag("routing-site-example.ru").performScrollTo().assertIsDisplayed()
                }
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun v110RoutingFilterTogglesAndCustomRulesTabWorkCleanlyWithoutCardClutter() {
        val directory = Files.createTempDirectory("yumi-routing-v110-").toFile()
        seedDemo(directory)
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update {
            it.copy(
                language = AppLanguage.English,
                themeMode = ThemeMode.Dark,
                providerRouting = true,
                blockQuic = true,
                blockAds = false,
            )
        }
        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(LocalAnimationsActive provides false, LocalBackdropDispatcher provides Dispatchers.Unconfined) {
                        Box(Modifier.requiredSize(1080.dp, 720.dp)) { YumiApp(model, Page.Routing) }
                    }
                }
                fun textField(tag: String) = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)))

                // v1.1.0 filter pills live cleanly inside AutoBypassBar.
                onNodeWithTag("routing-provider-switch").assertIsDisplayed().assertIsOn().performClick()
                waitUntil { !model.settings.value.providerRouting }
                onNodeWithTag("routing-provider-switch").assertIsOff()

                onNodeWithTag("routing-quic-switch").assertIsDisplayed().assertIsOn().performClick()
                waitUntil { !model.settings.value.blockQuic }
                onNodeWithTag("routing-quic-switch").assertIsOff()

                onNodeWithTag("routing-ads-switch").assertIsDisplayed().assertIsOff().performClick()
                waitUntil { model.settings.value.blockAds }
                onNodeWithTag("routing-ads-switch").assertIsOn()

                val opts = ConnectRequestFactory.options(model.settings.value, model.desktop.value)
                assertFalse(opts.blockQuic)
                assertTrue(opts.blockAds)

                // Unified right-panel tab switches cleanly from Mode Sites to Custom Rules.
                onNodeWithTag("routing-tab-mode-sites").assertIsSelected()
                onNodeWithTag("routing-tab-custom-rules").assertIsDisplayed().performClick()
                onNodeWithTag("routing-tab-custom-rules").assertIsSelected()
                onNodeWithTag("custom-rules-panel").assertIsDisplayed()

                // Invalid entry shows inline error without mutating settings.
                textField("custom-rule-input").performTextInput("not a valid rule")
                onNodeWithTag("custom-rule-add").performClick()
                onNodeWithTag("custom-rule-error").assertIsDisplayed()
                assertTrue(model.settings.value.customRules.isEmpty)

                // Add Proxy rule (domain) and geosite rule.
                textField("custom-rule-input").performTextReplacement("youtube.com")
                onNodeWithTag("custom-rule-add").performClick()
                waitUntil { "domain:youtube.com" in model.settings.value.customRules.proxy }
                onNodeWithTag("custom-rule-domain:youtube.com").assertIsDisplayed()

                // Switch to Direct action (SegmentedTrack) and add geosite:category-ru.
                onNodeWithTag("custom-rule-action-direct").performClick()
                onNodeWithTag("custom-rule-action-direct").assertIsSelected()
                textField("custom-rule-input").performTextReplacement("geosite:category-ru")
                onNodeWithTag("custom-rule-add").performClick()
                waitUntil { "geosite:category-ru" in model.settings.value.customRules.direct }
                onNodeWithTag("custom-rule-geosite:category-ru").assertIsDisplayed()

                // Switch to Block action, add CIDR, inline edit it, then remove it.
                onNodeWithTag("custom-rule-action-block").performClick()
                onNodeWithTag("custom-rule-action-block").assertIsSelected()
                textField("custom-rule-input").performTextReplacement("198.51.100.0/24")
                onNodeWithTag("custom-rule-add").performClick()
                waitUntil { "198.51.100.0/24" in model.settings.value.customRules.block }

                onNodeWithTag("custom-rule-edit-198.51.100.0/24").performClick()
                textField("custom-rule-edit-input").performTextReplacement("geoip:ru")
                onNodeWithTag("custom-rule-edit-save").performClick()
                waitUntil { "geoip:ru" in model.settings.value.customRules.block && "198.51.100.0/24" !in model.settings.value.customRules.block }

                onNodeWithTag("custom-rule-remove-geoip:ru").performClick()
                waitUntil { model.settings.value.customRules.block.isEmpty() }

                // Switching back to Mode Sites restores the mode sites controls cleanly.
                onNodeWithTag("routing-tab-mode-sites").performClick()
                onNodeWithTag("routing-sites-switch").assertIsDisplayed()
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }
}
