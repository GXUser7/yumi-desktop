package com.yumi.desktop

import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.JsonStore
import com.mydrop.vpn.data.SettingsRepository
import com.yumi.desktop.model.*
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import java.io.File
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionSettingsTest {
    private class Backend : TunnelBackend {
        val requests = mutableListOf<ServiceRequest>()
        var immediate = true
        var status = ServiceStatus(state = "disconnected", geoReady = true)
        override suspend fun request(request: ServiceRequest): ServiceStatus {
            requests += request
            when (request.command) {
                "connect" -> status = status.copy(state = if (immediate) "connected" else "connecting", nodeId = request.nodeId, connectedAt = 42)
                "disconnect" -> status = status.copy(state = "disconnected", nodeId = null, killSwitch = false)
            }
            return status
        }
        val connects get() = requests.filter { it.command == "connect" }
    }

    private class Fixture(scope: CoroutineScope) {
        val directory = Files.createTempDirectory("yumi-settings-test-").toFile()
        val backend = Backend()
        val model: DesktopModel
        init {
            SettingsRepository(directory, scope).update { it.copy(deviceId = "test", mtu = 1500, subscriptionAutoUpdate = false) }
            model = DesktopModel(backend, directory, scope,
                measureLatency = { node, _ -> LatencyResult(node.id, 10, 1) }, checkTunnel = { true })
            model.profiles.addNodes(listOf(ProxyNode("", "Test", "192.0.2.1", 443,
                ProxySettings.Vless("11111111-2222-3333-4444-555555555555")).identified()))
        }
        suspend fun close() { model.close(); directory.deleteRecursively() }
    }

    @Test fun dnsIsPresentOnTheVeryFirstConnectionWithoutSavingSettings() = runTest {
        val f = Fixture(backgroundScope)
        try {
            runCurrent()
            f.model.toggleConnection().join()
            assertEquals("https://1.1.1.1/dns-query", f.backend.connects.single().options!!.dns)
        } finally { f.close() }
    }

    @Test fun allTunnelOptionsApplyWithoutACallerRememberingTheReconnectFlag() = runTest {
        val f = Fixture(backgroundScope)
        try {
            runCurrent(); f.model.toggleConnection().join()
            val sharedChanges: List<(AppSettings) -> AppSettings> = listOf(
                { it.copy(remoteDns = "9.9.9.9") }, { it.copy(mtu = 1400) },
                { it.copy(enableIpv6 = true) }, { it.copy(bypassLan = false) },
            )
            sharedChanges.forEach { change ->
                val count = f.backend.connects.size
                f.model.changeSettings(change).join()
                assertEquals(count + 1, f.backend.connects.size)
                assertEquals(ConnectRequestFactory.options(f.model.settings.value, f.model.desktop.value), f.backend.connects.last().options)
            }
            val desktopChanges: List<(DesktopSettings) -> DesktopSettings> = listOf(
                { it.withSplitMode(SplitMode.OnlySelected) }, { it.updateActiveRules { r -> r.copy(applications = listOf("browser.exe")) } },
                { it.updateActiveRules { r -> r.copy(domains = listOf("example.com")) } }, { it.updateActiveRules { r -> r.copy(networks = listOf("192.0.2.0/24")) } },
                { it.copy(killSwitch = true) }, { it.copy(matchServerLocation = true) },
                { it.copy(bypassRussia = false) }, { it.copy(outboundAdapter = "Wi-Fi") },
            )
            desktopChanges.forEach { change ->
                val count = f.backend.connects.size
                f.model.changeDesktop(change(f.model.desktop.value)).join()
                assertEquals(count + 1, f.backend.connects.size)
                assertEquals(ConnectRequestFactory.options(f.model.settings.value, f.model.desktop.value), f.backend.connects.last().options)
            }
            f.model.changeSettings({ it.copy(themeMode = ThemeMode.Light) }).join()
            f.model.changeDesktop(f.model.desktop.value.copy(connectOnLaunch = true)).join()
            assertEquals(13, f.backend.connects.size, "Appearance and launch preferences must not rebuild a tunnel")

            // Ported core-affecting settings also rebuild without caller reconnect flags, while UI/ping settings stay quiet.
            val extraReconnectChanges: List<(AppSettings) -> AppSettings> = listOf(
                { it.copy(tlsFingerprint = TlsFingerprintOverride.Firefox) },
                { it.copy(fragmentMode = FragmentMode.TcpSegments) },
                { it.copy(fragmentLength = "10-20") },
                { it.copy(directDns = "9.9.9.9") },
                { it.copy(hijackDns = false) },
                { it.copy(blockQuic = false) },
                { it.copy(blockAds = true) },
                { it.copy(customRules = CustomRules(proxy = listOf("domain:blocked.example"))) },
                { it.copy(resolveServerAddress = false) },
                { it.copy(resolveDohUrl = "https://dns.google/dns-query") },
            )
            extraReconnectChanges.forEach { change ->
                val count = f.backend.connects.size
                f.model.changeSettings(change).join()
                assertEquals(count + 1, f.backend.connects.size)
            }
            val beforeDnsProfile = f.backend.connects.size
            val quad9 = DnsProfile(id = "quad9", name = "Quad9", url = "https://dns.quad9.net/dns-query")
            f.model.profiles.addDnsProfiles(listOf(quad9))
            f.model.selectDnsProfile(null).join()
            assertEquals(beforeDnsProfile + 1, f.backend.connects.size)
            f.model.selectDnsProfile(quad9.id).join()
            assertEquals(beforeDnsProfile + 2, f.backend.connects.size)
            assertEquals("https://dns.quad9.net/dns-query", f.backend.connects.last().options!!.dns)
            f.model.removeDnsProfile(quad9.id).join()
            assertEquals(beforeDnsProfile + 3, f.backend.connects.size)

            val quietCount = f.backend.connects.size
            f.model.changeSettings({
                it.copy(
                    settingsMode = SettingsMode.Simple,
                    showRecommendedBadges = false,
                    pingMode = PingMode.Tcp,
                    probeUrl = "https://cp.cloudflare.com/generate_204",
                )
            }).join()
            assertEquals(quietCount, f.backend.connects.size, "SettingsMode and probe settings must not rebuild a tunnel")
        } finally { f.close() }
    }

    @Test fun routingListTogglesRebuildOnlyWhenActiveRulesActuallyChange() = runTest {
        val f = Fixture(backgroundScope)
        try {
            runCurrent()
            f.model.changeDesktop({
                it.copy(
                    applications = listOf("browser.exe"),
                    domains = listOf("example.com"),
                    networks = listOf("192.0.2.0/24"),
                )
            }).join()
            f.model.toggleConnection().join()
            assertEquals(1, f.backend.connects.size)
            assertEquals(listOf("browser.exe"), f.backend.connects.last().options!!.applications)
            assertEquals(listOf("example.com"), f.backend.connects.last().options!!.domains)

            f.model.changeDesktop({ it.copy(applicationsEnabled = false) }).join()
            assertEquals(2, f.backend.connects.size)
            assertEquals(emptyList(), f.backend.connects.last().options!!.applications)
            assertEquals(listOf("browser.exe"), f.model.desktop.value.applications)

            // Editing a paused list keeps the tunnel steady until it is turned back on.
            f.model.changeDesktop({ it.copy(applications = listOf("browser.exe", "chat.exe")) }).join()
            assertEquals(2, f.backend.connects.size)

            f.model.changeDesktop({ it.copy(applicationsEnabled = true) }).join()
            assertEquals(3, f.backend.connects.size)
            assertEquals(listOf("browser.exe", "chat.exe"), f.backend.connects.last().options!!.applications)

            f.model.changeDesktop({ it.copy(sitesEnabled = false) }).join()
            assertEquals(4, f.backend.connects.size)
            assertEquals(emptyList(), f.backend.connects.last().options!!.domains)
            assertEquals(emptyList(), f.backend.connects.last().options!!.networks)
            assertEquals(listOf("example.com"), f.model.desktop.value.domains)

            f.model.changeDesktop({ it.copy(domains = listOf("example.org")) }).join()
            assertEquals(4, f.backend.connects.size)

            f.model.changeDesktop({ it.copy(sitesEnabled = true) }).join()
            assertEquals(5, f.backend.connects.size)
            assertEquals(listOf("example.org"), f.backend.connects.last().options!!.domains)
            assertEquals(listOf("192.0.2.0/24"), f.backend.connects.last().options!!.networks)
        } finally { f.close() }
    }

    @Test fun changesDuringStartupAreAppliedOnceWithTheLatestValues() = runTest {
        val f = Fixture(backgroundScope)
        try {
            runCurrent(); f.backend.immediate = false; f.model.toggleConnection().join()
            f.model.changeSettings({ it.copy(remoteDns = "9.9.9.9") }, true).join()
            f.model.changeSettings({ it.copy(remoteDns = "1.0.0.1", mtu = 1400) }).join()
            f.model.changeDesktop(f.model.desktop.value.copy(bypassRussia = false)).join()
            assertEquals(1, f.backend.connects.size)
            f.backend.immediate = true
            f.backend.status = f.backend.status.copy(state = "connected")
            advanceTimeBy(1001); runCurrent()
            assertEquals(2, f.backend.connects.size)
            assertEquals("1.0.0.1", f.backend.connects.last().options!!.dns)
            assertEquals(1400, f.backend.connects.last().options!!.mtu)
            assertFalse(f.backend.connects.last().options!!.bypassRussia)
            advanceTimeBy(3000); runCurrent()
            assertEquals(2, f.backend.connects.size)
        } finally { f.close() }
    }

    @Test fun turningOffAKillSwitchStillReleasesAFailedTunnel() = runTest {
        val f = Fixture(backgroundScope)
        try {
            runCurrent()
            f.model.changeDesktop(f.model.desktop.value.copy(killSwitch = true)).join()
            f.backend.status = f.backend.status.copy(state = "failed", killSwitch = true)
            advanceTimeBy(1001); runCurrent()
            f.model.changeDesktop(f.model.desktop.value.copy(killSwitch = false)).join()
            assertEquals(1, f.backend.requests.count { it.command == "disconnect" })
            assertFalse(f.model.status.value.killSwitch)
        } finally { f.close() }
    }

    @Test fun switchingSplitModeRebuildsTunnelWithIndependentPerModeListsAndToggles() = runTest {
        val f = Fixture(backgroundScope)
        try {
            runCurrent()
            f.model.changeDesktop({
                it.updateActiveRules { r ->
                    r.copy(
                        applications = listOf("bypass.exe"),
                        domains = listOf("direct.ru"),
                        networks = listOf("203.0.113.0/24"),
                    )
                }
            }).join()
            f.model.toggleConnection().join()
            assertEquals(1, f.backend.connects.size)
            assertEquals(SplitMode.ExceptSelected, f.backend.connects.last().options!!.splitMode)
            assertEquals(listOf("bypass.exe"), f.backend.connects.last().options!!.applications)
            assertEquals(listOf("direct.ru"), f.backend.connects.last().options!!.domains)

            // Switching to OnlySelected gives a clean separate list and rebuilds the tunnel.
            f.model.changeDesktop({ it.withSplitMode(SplitMode.OnlySelected) }).join()
            assertEquals(2, f.backend.connects.size)
            assertEquals(SplitMode.OnlySelected, f.backend.connects.last().options!!.splitMode)
            assertEquals(emptyList(), f.backend.connects.last().options!!.applications)
            assertEquals(emptyList(), f.backend.connects.last().options!!.domains)

            // Populate OnlySelected and pause its sites independently.
            f.model.changeDesktop({
                it.updateActiveRules { r ->
                    r.copy(
                        applications = listOf("vpn-only.exe"),
                        domains = listOf("blocked.org"),
                        sitesEnabled = false,
                    )
                }
            }).join()
            assertEquals(3, f.backend.connects.size)
            assertEquals(listOf("vpn-only.exe"), f.backend.connects.last().options!!.applications)
            assertEquals(emptyList(), f.backend.connects.last().options!!.domains)

            // Switching back to ExceptSelected restores its saved rules and enabled flags.
            f.model.changeDesktop({ it.withSplitMode(SplitMode.ExceptSelected) }).join()
            assertEquals(4, f.backend.connects.size)
            assertEquals(SplitMode.ExceptSelected, f.backend.connects.last().options!!.splitMode)
            assertEquals(listOf("bypass.exe"), f.backend.connects.last().options!!.applications)
            assertEquals(listOf("direct.ru"), f.backend.connects.last().options!!.domains)
            assertEquals(listOf("203.0.113.0/24"), f.backend.connects.last().options!!.networks)
            assertTrue(f.model.desktop.value.sitesEnabled)

            // Switching to OnlySelected again restores vpn-only.exe + saved blocked.org (still paused).
            f.model.changeDesktop({ it.withSplitMode(SplitMode.OnlySelected) }).join()
            assertEquals(5, f.backend.connects.size)
            assertEquals(listOf("vpn-only.exe"), f.backend.connects.last().options!!.applications)
            assertEquals(emptyList(), f.backend.connects.last().options!!.domains)
            assertEquals(listOf("blocked.org"), f.model.desktop.value.domains)
            assertFalse(f.model.desktop.value.sitesEnabled)
        } finally { f.close() }
    }

    @Test fun startupNormalizesLegacyApplicationPathsAcrossBothSavedModesAndPersistsToDisk() = runTest {
        val directory = Files.createTempDirectory("yumi-legacy-paths-test-").toFile()
        SettingsRepository(directory, backgroundScope).update { it.copy(deviceId = "test", mtu = 1500, subscriptionAutoUpdate = false) }
        File(directory, "desktop.json").writeText(
            """
            {
              "splitMode": "ExceptSelected",
              "applications": ["C:\\Program Files\\Google\\Chrome\\chrome.exe", "chrome.exe"],
              "applicationsEnabled": false,
              "domains": ["example.ru"],
              "onlySelectedRules": {
                "applications": ["C:/Apps/Discord/Discord.exe", "Discord.exe"],
                "applicationsEnabled": true,
                "domains": ["discord.com"],
                "networks": ["198.51.100.0/24"],
                "sitesEnabled": false
              }
            }
            """.trimIndent(),
        )
        val model = DesktopModel(Backend(), directory, backgroundScope,
            measureLatency = { node, _ -> LatencyResult(node.id, 10, 1) }, checkTunnel = { true })
        try {
            assertEquals(listOf("chrome.exe"), model.desktop.value.applications)
            assertFalse(model.desktop.value.applicationsEnabled)
            assertEquals(listOf("chrome.exe"), model.desktop.value.exceptSelectedRules!!.applications)
            assertEquals(listOf("Discord.exe"), model.desktop.value.onlySelectedRules!!.applications)
            assertFalse(model.desktop.value.onlySelectedRules!!.sitesEnabled)

            // Persisted normalized settings reload cleanly from disk.
            val reloaded = JsonStore(File(directory, "desktop.json"), DesktopSettings.serializer(), DesktopSettings(), backgroundScope).value
            assertEquals(listOf("chrome.exe"), reloaded.applications)
            assertEquals(listOf("chrome.exe"), reloaded.exceptSelectedRules!!.applications)
            assertEquals(listOf("Discord.exe"), reloaded.onlySelectedRules!!.applications)
            assertEquals(listOf("discord.com"), reloaded.onlySelectedRules!!.domains)
            assertEquals(listOf("198.51.100.0/24"), reloaded.onlySelectedRules!!.networks)
        } finally {
            model.close()
            directory.deleteRecursively()
        }
    }

    @Test fun startupMigratesInheritedAndroidDefaultMtuTo1500AndPreservesCustomMtu() = runTest {
        val migratedDir = Files.createTempDirectory("yumi-mtu-migrate-test-").toFile()
        val customDir = Files.createTempDirectory("yumi-mtu-custom-test-").toFile()
        val freshDir = Files.createTempDirectory("yumi-mtu-fresh-test-").toFile()
        try {
            SettingsRepository(migratedDir, backgroundScope).update {
                it.copy(deviceId = "existing-device", mtu = 9000, subscriptionAutoUpdate = false, subscriptionUpdateOnStart = false)
            }
            val migratedModel = DesktopModel(
                Backend(), migratedDir, backgroundScope,
                measureLatency = { node, _ -> LatencyResult(node.id, 10, 1) }, checkTunnel = { true },
            )
            try {
                assertEquals(1500, migratedModel.settings.value.mtu)
                assertEquals("existing-device", migratedModel.settings.value.deviceId)
                val reloaded = SettingsRepository(migratedDir, backgroundScope).value
                assertEquals(1500, reloaded.mtu)
                assertEquals("existing-device", reloaded.deviceId)
            } finally {
                migratedModel.close()
            }

            SettingsRepository(customDir, backgroundScope).update {
                it.copy(deviceId = "custom-device", mtu = 1400, subscriptionAutoUpdate = false, subscriptionUpdateOnStart = false)
            }
            val customModel = DesktopModel(
                Backend(), customDir, backgroundScope,
                measureLatency = { node, _ -> LatencyResult(node.id, 10, 1) }, checkTunnel = { true },
            )
            try {
                assertEquals(1400, customModel.settings.value.mtu)
                assertEquals(1400, SettingsRepository(customDir, backgroundScope).value.mtu)
            } finally {
                customModel.close()
            }

            val freshModel = DesktopModel(
                Backend(), freshDir, backgroundScope,
                measureLatency = { node, _ -> LatencyResult(node.id, 10, 1) }, checkTunnel = { true },
            )
            try {
                assertTrue(freshModel.settings.value.deviceId.isNotBlank())
                assertEquals(1500, freshModel.settings.value.mtu)
                assertEquals(RoutingMode.Global, freshModel.settings.value.routingMode)
            } finally {
                freshModel.close()
            }
        } finally {
            migratedDir.deleteRecursively()
            customDir.deleteRecursively()
            freshDir.deleteRecursively()
        }
    }

    @Test fun remoteDnsValidationNormalizesDomainsAndRejectsWildcardsOrLocalTargets() {
        assertEquals("example.com", validateRemoteDns(" Example.COM. "))
        assertEquals("https://dns.google/dns-query", validateRemoteDns("HTTPS://DNS.Google./dns-query"))
        assertEquals("https://[2606:4700:4700::1111]/dns-query", validateRemoteDns("https://[2606:4700:4700::1111]/dns-query"))
        assertEquals("tcp://8.8.8.8:53", validateRemoteDns("TCP://8.8.8.8:53"))
        assertEquals("1.1.1.1", validateRemoteDns("1.1.1.1"))
        assertNull(validateRemoteDns("*.example.com"))
        assertNull(validateRemoteDns("https://*.example.com/dns-query"))
        assertNull(validateRemoteDns("localhost"))
        assertNull(validateRemoteDns("https://localhost/dns-query"))
        assertNull(validateRemoteDns("fakedns"))
        assertNull(validateRemoteDns("udp://user@1.1.1.1"))
        assertNull(validateRemoteDns("1.1.1.1/24"))
    }
}
