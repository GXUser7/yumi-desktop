package com.yumi.desktop.model

import com.mydrop.vpn.core.model.AppSettings
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopSettingsTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val windows = System.getProperty("os.name").startsWith("Windows")

    @Test fun legacyExceptSelectedJsonPreservesRulesAndStartsOnlySelectedEmpty() {
        val legacy = json.decodeFromString(
            DesktopSettings.serializer(),
            """
            {
              "applications": ["Telegram.exe", "chrome.exe"],
              "applicationsEnabled": false,
              "domains": ["example.ru"],
              "networks": ["203.0.113.0/24"],
              "sitesEnabled": true
            }
            """.trimIndent(),
        )
        assertEquals(SplitMode.ExceptSelected, legacy.splitMode)
        assertNull(legacy.exceptSelectedRules)
        assertNull(legacy.onlySelectedRules)
        assertEquals(listOf("Telegram.exe", "chrome.exe"), legacy.rulesFor(SplitMode.ExceptSelected).applications)
        assertFalse(legacy.rulesFor(SplitMode.ExceptSelected).applicationsEnabled)
        assertEquals(SplitRuleSet(), legacy.rulesFor(SplitMode.OnlySelected))

        val switched = legacy.withSplitMode(SplitMode.OnlySelected)
        assertEquals(SplitMode.OnlySelected, switched.splitMode)
        assertEquals(emptyList<String>(), switched.applications)
        assertTrue(switched.applicationsEnabled)
        assertEquals(emptyList<String>(), switched.domains)
        assertEquals(emptyList<String>(), switched.networks)
        assertTrue(switched.sitesEnabled)
        assertEquals(
            SplitRuleSet(
                applications = listOf("Telegram.exe", "chrome.exe"),
                applicationsEnabled = false,
                domains = listOf("example.ru"),
                networks = listOf("203.0.113.0/24"),
                sitesEnabled = true,
            ),
            switched.exceptSelectedRules,
        )

        val editedOnly = switched.updateActiveRules {
            it.copy(
                applications = listOf("Discord.exe"),
                domains = listOf("youtube.com"),
                networks = listOf("198.51.100.7"),
                sitesEnabled = false,
            )
        }
        val onlyOptions = ConnectRequestFactory.options(AppSettings(), editedOnly)
        assertEquals(SplitMode.OnlySelected, onlyOptions.splitMode)
        assertEquals(listOf("Discord.exe"), onlyOptions.applications)
        assertEquals(emptyList<String>(), onlyOptions.domains)
        assertEquals(emptyList<String>(), onlyOptions.networks)

        val restored = editedOnly.withSplitMode(SplitMode.ExceptSelected)
        assertEquals(SplitMode.ExceptSelected, restored.splitMode)
        assertEquals(listOf("Telegram.exe", "chrome.exe"), restored.applications)
        assertFalse(restored.applicationsEnabled)
        assertEquals(listOf("example.ru"), restored.domains)
        assertEquals(listOf("203.0.113.0/24"), restored.networks)
        assertTrue(restored.sitesEnabled)
        assertEquals(
            SplitRuleSet(
                applications = listOf("Discord.exe"),
                applicationsEnabled = true,
                domains = listOf("youtube.com"),
                networks = listOf("198.51.100.7"),
                sitesEnabled = false,
            ),
            restored.onlySelectedRules,
        )

        val exceptOptions = ConnectRequestFactory.options(AppSettings(), restored)
        assertEquals(SplitMode.ExceptSelected, exceptOptions.splitMode)
        assertEquals(emptyList<String>(), exceptOptions.applications)
        assertEquals(listOf("example.ru"), exceptOptions.domains)
        assertEquals(listOf("203.0.113.0/24"), exceptOptions.networks)

        // Round-trip through JSON preserves both modes independently.
        val reloaded = json.decodeFromString(
            DesktopSettings.serializer(),
            json.encodeToString(DesktopSettings.serializer(), restored),
        )
        assertEquals(restored, reloaded)
        val backToOnly = reloaded.withSplitMode(SplitMode.OnlySelected)
        assertEquals(listOf("Discord.exe"), backToOnly.applications)
        assertTrue(backToOnly.applicationsEnabled)
        assertEquals(listOf("youtube.com"), backToOnly.domains)
        assertEquals(listOf("198.51.100.7"), backToOnly.networks)
        assertFalse(backToOnly.sitesEnabled)
    }

    @Test fun legacyOnlySelectedJsonPreservesRulesAndStartsExceptSelectedEmpty() {
        val legacy = json.decodeFromString(
            DesktopSettings.serializer(),
            """
            {
              "splitMode": "OnlySelected",
              "applications": ["Discord.exe"],
              "applicationsEnabled": true,
              "domains": ["discord.com"],
              "networks": ["192.0.2.0/24"],
              "sitesEnabled": false
            }
            """.trimIndent(),
        )
        assertEquals(SplitMode.OnlySelected, legacy.splitMode)
        assertEquals(SplitRuleSet(), legacy.rulesFor(SplitMode.ExceptSelected))

        val inExcept = legacy.withSplitMode(SplitMode.ExceptSelected)
        assertEquals(SplitMode.ExceptSelected, inExcept.splitMode)
        assertEquals(emptyList<String>(), inExcept.applications)
        assertTrue(inExcept.applicationsEnabled)
        assertEquals(emptyList<String>(), inExcept.domains)
        assertEquals(emptyList<String>(), inExcept.networks)
        assertTrue(inExcept.sitesEnabled)

        val editedExcept = inExcept.updateActiveRules {
            it.copy(applications = listOf("steam.exe"), domains = listOf("gosuslugi.ru"), applicationsEnabled = false)
        }
        val backToOnly = editedExcept.withSplitMode(SplitMode.OnlySelected)
        assertEquals(SplitMode.OnlySelected, backToOnly.splitMode)
        assertEquals(listOf("Discord.exe"), backToOnly.applications)
        assertTrue(backToOnly.applicationsEnabled)
        assertEquals(listOf("discord.com"), backToOnly.domains)
        assertEquals(listOf("192.0.2.0/24"), backToOnly.networks)
        assertFalse(backToOnly.sitesEnabled)
        assertEquals(listOf("steam.exe"), backToOnly.rulesFor(SplitMode.ExceptSelected).applications)
        assertFalse(backToOnly.rulesFor(SplitMode.ExceptSelected).applicationsEnabled)
        assertEquals(listOf("gosuslugi.ru"), backToOnly.rulesFor(SplitMode.ExceptSelected).domains)
    }

    @Test fun switchingToCurrentSplitModeIsANoOp() {
        val settings = DesktopSettings(
            splitMode = SplitMode.ExceptSelected,
            applications = listOf("chrome.exe"),
            domains = listOf("example.ru"),
        )
        assertSame(settings, settings.withSplitMode(SplitMode.ExceptSelected))
    }

    @Test fun normalizedApplicationsCleansTopLevelAndBothSavedRuleSets() {
        val raw = DesktopSettings(
            splitMode = SplitMode.ExceptSelected,
            applications = listOf("C:\\Program Files\\Google\\Chrome\\chrome.exe", "chrome.exe", "Telegram", ""),
            applicationsEnabled = false,
            domains = listOf("example.ru"),
            exceptSelectedRules = SplitRuleSet(
                applications = listOf("C:/Legacy/Path/chrome.exe"),
                applicationsEnabled = false,
                domains = listOf("example.ru"),
            ),
            onlySelectedRules = SplitRuleSet(
                applications = listOf("C:\\Users\\user\\AppData\\Local\\Discord\\Discord.exe", "Discord.exe", "Firefox", "bad\napp"),
                applicationsEnabled = true,
                domains = listOf("youtube.com"),
                networks = listOf("198.51.100.0/24"),
                sitesEnabled = false,
            ),
        )

        val normalized = raw.normalizedApplications()
        val expectedActive = listOf("chrome.exe", if (windows) "Telegram.exe" else "Telegram")
        val expectedOnly = listOf("Discord.exe", if (windows) "Firefox.exe" else "Firefox")

        val exceptSlot = normalized.exceptSelectedRules!!
        assertEquals(expectedActive, normalized.applications)
        assertFalse(normalized.applicationsEnabled)
        assertEquals(expectedActive, exceptSlot.applications)
        assertFalse(exceptSlot.applicationsEnabled)
        assertEquals(listOf("example.ru"), exceptSlot.domains)

        val onlySlot = normalized.onlySelectedRules!!
        assertEquals(expectedOnly, onlySlot.applications)
        assertTrue(onlySlot.applicationsEnabled)
        assertEquals(listOf("youtube.com"), onlySlot.domains)
        assertEquals(listOf("198.51.100.0/24"), onlySlot.networks)
        assertFalse(onlySlot.sitesEnabled)

        // Calling normalizedApplications on an already clean instance returns the exact same instance.
        assertSame(normalized, normalized.normalizedApplications())

        // Switching to OnlySelected exposes the normalized inactive slot immediately.
        val switched = normalized.withSplitMode(SplitMode.OnlySelected)
        assertEquals(expectedOnly, switched.applications)
        assertFalse(switched.sitesEnabled)
    }

    @Test fun normalizedApplicationsHandlesLegacyJsonWithoutSavedSlots() {
        val legacy = DesktopSettings(
            splitMode = SplitMode.OnlySelected,
            applications = listOf("C:/Apps/Telegram/Telegram.exe", "Telegram.exe"),
            domains = listOf("t.me"),
        )
        val normalized = legacy.normalizedApplications()
        val onlySlot = normalized.onlySelectedRules!!
        assertEquals(listOf("Telegram.exe"), normalized.applications)
        assertEquals(listOf("Telegram.exe"), onlySlot.applications)
        assertEquals(listOf("t.me"), onlySlot.domains)
        assertNull(normalized.exceptSelectedRules)
    }

    @Test fun minimizeToTrayOnCloseDefaultsTrueForLegacyJsonAndRoundTripsFalse() {
        val legacy = json.decodeFromString(
            DesktopSettings.serializer(),
            """{"splitMode":"ExceptSelected","killSwitch":true}""",
        )
        assertTrue(legacy.minimizeToTrayOnClose)
        assertTrue(DesktopSettings().minimizeToTrayOnClose)

        val quitOnClose = legacy.copy(minimizeToTrayOnClose = false)
        val encoded = json.encodeToString(DesktopSettings.serializer(), quitOnClose)
        val decoded = json.decodeFromString(DesktopSettings.serializer(), encoded)
        assertFalse(decoded.minimizeToTrayOnClose)
        assertTrue(decoded.killSwitch)
    }
}
