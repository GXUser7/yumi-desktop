package com.mydrop.vpn.data

import com.yumi.desktop.model.DesktopSettings
import com.yumi.desktop.model.SplitMode
import com.yumi.desktop.model.SplitRuleSet
import java.nio.file.Files
import java.io.File
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.*
import org.junit.Test

class DesktopStoreTest {
    @Test fun successfulWriteIsImmediatelyDurable() {
        val directory=Files.createTempDirectory("yumi-store").toFile()
        val file=File(directory,"settings.json")
        val store=JsonStore(file,String.serializer(),"default",TestScope())
        store.update{"saved"}
        assertEquals("saved",JsonStore(file,String.serializer(),"default",TestScope()).value)
        file.delete();directory.delete()
    }
    @Test fun failedWriteDoesNotPublishUnsavedState() {
        val directory=Files.createTempDirectory("yumi-write-failure").toFile()
        val blocker=File(directory,"not-a-directory").apply{writeText("fixture")}
        val store=JsonStore(File(blocker,"settings.json"),String.serializer(),"old",TestScope())
        assertThrows(Exception::class.java){store.update{"new"}}
        assertEquals("old",store.value)
        blocker.delete();directory.delete()
    }
    @Test fun relativeFileAndCorruptRecoveryWorkSafely() {
        val tempDir = Files.createTempDirectory("yumi-corrupt").toFile()
        try {
            val file = File(tempDir, "settings.json").apply { writeText("{corrupt") }
            var failed = false
            val store = JsonStore(file, String.serializer(), "fallback", TestScope()) { failed = true }
            assertTrue(failed)
            assertEquals("fallback", store.value)
            assertTrue(tempDir.listFiles()?.any { it.name.startsWith("settings.json.corrupt-") } == true)
            // Relative path without explicit parent should resolve parentFile via absoluteFile.
            val relativeName = "yumi-rel-test-${System.nanoTime()}.json"
            val relFile = File(relativeName)
            try {
                val relStore = JsonStore(relFile, String.serializer(), "init", TestScope())
                relStore.update { "ok" }
                assertEquals("ok", relStore.value)
            } finally {
                relFile.delete()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun desktopJsonStorePreservesPerModeRuleSetsAndNormalizesLegacyPaths() {
        val tempDir = Files.createTempDirectory("yumi-desktop-store-").toFile()
        try {
            val file = File(tempDir, "desktop.json")
            file.writeText(
                """
                {
                  "splitMode": "ExceptSelected",
                  "applications": ["C:/Program Files/Google/Chrome/chrome.exe", "chrome.exe"],
                  "applicationsEnabled": false,
                  "domains": ["example.ru"],
                  "networks": ["203.0.113.0/24"],
                  "sitesEnabled": true
                }
                """.trimIndent(),
            )

            val firstStore = JsonStore(file, DesktopSettings.serializer(), DesktopSettings(), TestScope())
            firstStore.update { it.normalizedApplications() }
            assertEquals(listOf("chrome.exe"), firstStore.value.applications)
            assertFalse(firstStore.value.applicationsEnabled)

            firstStore.update {
                it.withSplitMode(SplitMode.OnlySelected).updateActiveRules { rules ->
                    rules.copy(
                        applications = listOf("C:\\Program Files\\Discord\\Discord.exe", "Discord.exe"),
                        applicationsEnabled = true,
                        domains = listOf("discord.com"),
                        networks = listOf("198.51.100.0/24"),
                        sitesEnabled = false,
                    )
                }.normalizedApplications()
            }

            val reloadedStore = JsonStore(file, DesktopSettings.serializer(), DesktopSettings(), TestScope())
            assertEquals(SplitMode.OnlySelected, reloadedStore.value.splitMode)
            assertEquals(listOf("Discord.exe"), reloadedStore.value.applications)
            assertTrue(reloadedStore.value.applicationsEnabled)
            assertEquals(listOf("discord.com"), reloadedStore.value.domains)
            assertEquals(listOf("198.51.100.0/24"), reloadedStore.value.networks)
            assertFalse(reloadedStore.value.sitesEnabled)
            assertEquals(
                SplitRuleSet(
                    applications = listOf("chrome.exe"),
                    applicationsEnabled = false,
                    domains = listOf("example.ru"),
                    networks = listOf("203.0.113.0/24"),
                    sitesEnabled = true,
                ),
                reloadedStore.value.exceptSelectedRules,
            )

            val backToExcept = reloadedStore.value.withSplitMode(SplitMode.ExceptSelected)
            assertEquals(listOf("chrome.exe"), backToExcept.applications)
            assertFalse(backToExcept.applicationsEnabled)
            assertEquals(listOf("example.ru"), backToExcept.domains)
            assertEquals(listOf("203.0.113.0/24"), backToExcept.networks)
            assertTrue(backToExcept.sitesEnabled)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
