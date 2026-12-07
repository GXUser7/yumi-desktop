package com.yumi.desktop

import com.mydrop.vpn.core.format.Elapsed
import com.mydrop.vpn.core.format.elapsedSince
import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.*
import com.yumi.desktop.model.*
import com.yumi.desktop.platform.PortableEnvironment
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.*
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class StartupConnectionTest {
    private class Backend(var state: String = "disconnected", var unavailablePolls: Int = 0) : TunnelBackend {
        val commands = mutableListOf<ServiceRequest>()
        override suspend fun request(request: ServiceRequest): ServiceStatus {
            commands.add(request)
            when (request.command) {
                "status" -> if (unavailablePolls-- > 0) return ServiceStatus(state = "unavailable")
                "connect" -> state = "connected"
                "disconnect" -> state = "disconnected"
            }
            return ServiceStatus(state = state, geoReady = true)
        }
        val connects get() = commands.filter { it.command == "connect" }
    }

    private class Fixture(scope: CoroutineScope, enabled: Boolean, selected: Boolean = true, val backend: Backend = Backend()) {
        val directory = Files.createTempDirectory("yumi-startup-test-").toFile()
        val node = ProxyNode("", "Chosen", "192.0.2.10", 443, ProxySettings.Vless("11111111-2222-3333-4444-555555555555")).identified()
        val model: DesktopModel
        init {
            SettingsRepository(directory, scope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
            JsonStore(File(directory, "desktop.json"), DesktopSettings.serializer(), DesktopSettings(), scope).update {
                it.copy(connectOnLaunch = enabled, bypassRussia = false)
            }
            if (selected) ProfileRepository(directory, scope).addNodes(listOf(node))
            model = DesktopModel(backend, directory, scope)
        }
        suspend fun close() {
            model.close()
            check(directory.parentFile.canonicalFile == File(System.getProperty("java.io.tmpdir")).canonicalFile && directory.name.startsWith("yumi-startup-test-"))
            directory.deleteRecursively()
        }
    }

    @Test fun disabledByDefaultAndNoImplicitServerSelection() = runTest {
        assertFalse(DesktopSettings().connectOnLaunch)
        val fixture = Fixture(backgroundScope, enabled = false)
        try { runCurrent(); advanceTimeBy(5000); runCurrent(); assertTrue(fixture.backend.connects.isEmpty()) }
        finally { fixture.close() }
    }

    @Test fun waitsForServiceAndConnectsChosenServerOnlyOnce() = runTest {
        val fixture = Fixture(backgroundScope, true, backend = Backend(unavailablePolls = 2))
        try {
            runCurrent()
            assertTrue(fixture.backend.connects.isEmpty())
            advanceTimeBy(2001); runCurrent()
            assertEquals(listOf(fixture.node.id), fixture.backend.connects.map { it.nodeId })
            fixture.model.toggleConnection().join()
            advanceTimeBy(5000); runCurrent()
            assertEquals("disconnected", fixture.backend.state)
            assertEquals(1, fixture.backend.connects.size, "A manual disconnect must cancel startup connection")
        } finally { fixture.close() }
    }

    @Test fun noServersMeansNoStartupConnection() = runTest {
        val fixture = Fixture(backgroundScope, true, selected = false)
        try { runCurrent(); advanceTimeBy(3000); runCurrent(); assertTrue(fixture.backend.connects.isEmpty()); assertNull(fixture.model.message.value) }
        finally { fixture.close() }
    }

    @Test fun anExistingTunnelIsNotReplaced() = runTest {
        val fixture = Fixture(backgroundScope, true, backend = Backend(state = "connected"))
        try { runCurrent(); advanceTimeBy(3000); runCurrent(); assertTrue(fixture.backend.connects.isEmpty()) }
        finally { fixture.close() }
    }

    @Test fun failedStartupDoesNotRetryForever() = runTest {
        val fixture = Fixture(backgroundScope, true, backend = Backend(state = "failed"))
        try { runCurrent(); fixture.backend.state = "disconnected"; advanceTimeBy(3000); runCurrent(); assertTrue(fixture.backend.connects.isEmpty()) }
        finally { fixture.close() }
    }

    @Test fun turningTheSettingOnDoesNotConnectUntilTheNextLaunch() = runTest {
        val fixture = Fixture(backgroundScope, false)
        try {
            runCurrent()
            fixture.model.changeDesktop(fixture.model.desktop.value.copy(connectOnLaunch = true)).join()
            advanceTimeBy(3000); runCurrent()
            assertTrue(fixture.backend.connects.isEmpty())
            assertTrue(JsonStore(File(fixture.directory, "desktop.json"), DesktopSettings.serializer(), DesktopSettings(), backgroundScope).value.connectOnLaunch)
        } finally { fixture.close() }
    }

    @Test fun closeDisconnectsKillSwitchAndDisconnectingStatesWithTimeoutAndClearsActiveSnapshot() = runTest {
        val directory = Files.createTempDirectory("yumi-close-killswitch-").toFile()
        try {
            SettingsRepository(directory, backgroundScope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
            val node = ProxyNode("", "Chosen", "192.0.2.10", 443, ProxySettings.Vless("11111111-2222-3333-4444-555555555555")).identified()
            ProfileRepository(directory, backgroundScope).addNodes(listOf(node))
            val disconnects = mutableListOf<String>()
            val backend = object : TunnelBackend {
                var status = ServiceStatus(state = "connected", nodeId = node.id, connectedAt = 10L, killSwitch = true, geoReady = true)
                override suspend fun request(request: ServiceRequest): ServiceStatus {
                    if (request.command == "disconnect") {
                        disconnects += request.command
                        status = ServiceStatus(state = "disconnected", killSwitch = false, geoReady = true)
                    }
                    return status
                }
            }
            val model = DesktopModel(backend, directory, backgroundScope, measureLatency = { n, _ -> LatencyResult(n.id, 10, 1) }, checkTunnel = { true })
            runCurrent()
            assertNotNull(model.activeNode.value)
            backend.status = ServiceStatus(state = "failed", killSwitch = true, geoReady = true)
            advanceTimeBy(1001); runCurrent()
            model.close()
            assertEquals(listOf("disconnect"), disconnects)
            val saved = JsonStore(File(directory, "active-connection.json"), ActiveConnection.serializer(), ActiveConnection(), backgroundScope).value
            assertEquals(ActiveConnection(), saved)
        } finally { directory.deleteRecursively() }
    }

    @Test fun closeDoesNotHangWhenDisconnectTimesOut() = runTest {
        val directory = Files.createTempDirectory("yumi-close-timeout-").toFile()
        try {
            SettingsRepository(directory, backgroundScope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
            val backend = object : TunnelBackend {
                override suspend fun request(request: ServiceRequest): ServiceStatus {
                    if (request.command == "disconnect") kotlinx.coroutines.awaitCancellation()
                    return ServiceStatus(state = "disconnecting", killSwitch = true, geoReady = true)
                }
            }
            val model = DesktopModel(backend, directory, backgroundScope)
            runCurrent()
            model.close()
            assertEquals(ActiveConnection(), JsonStore(File(directory, "active-connection.json"), ActiveConnection.serializer(), ActiveConnection(), backgroundScope).value)
        } finally { directory.deleteRecursively() }
    }

    @Test fun importTextSupportsDeepLinkAndDnsUriAndSurfacesRefreshError() = runTest {
        val directory = Files.createTempDirectory("yumi-import-test-").toFile()
        try {
            SettingsRepository(directory, backgroundScope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
            val model = DesktopModel(Backend(), directory, backgroundScope)
            try {
                runCurrent()
                model.importText("https://dns.google/dns-query").join()
                assertEquals("https://dns.google/dns-query", model.settings.value.remoteDns)
                assertTrue(model.profiles.state.value.dnsProfiles.any { it.url == "https://dns.google/dns-query" })

                val nodeTarget = "vless://11111111-2222-3333-4444-555555555555@192.0.2.50:443?security=tls#DeepNode"
                model.importText("happ://add/$nodeTarget").join()
                assertTrue(model.profiles.nodes.any { it.name == "DeepNode" })

                // Unreachable subscription URL via deep link must surface a refresh error message.
                model.importText("mydrop://add/https://127.0.0.1:1/unreachable-sub").join()
                assertNotNull(model.message.value)
            } finally { model.close() }
        } finally { directory.deleteRecursively() }
    }

    @Test fun startupAutoConnectBoundsInitialRefreshWaitToFourSeconds() = runTest {
        val directory = Files.createTempDirectory("yumi-startup-refresh-").toFile()
        try {
            SettingsRepository(directory, backgroundScope).update {
                it.copy(deviceId = "test", subscriptionAutoUpdate = true)
            }
            JsonStore(File(directory, "desktop.json"), DesktopSettings.serializer(), DesktopSettings(), backgroundScope).update {
                it.copy(connectOnLaunch = true, bypassRussia = false)
            }
            val node = ProxyNode("", "Chosen", "192.0.2.10", 443, ProxySettings.Vless("11111111-2222-3333-4444-555555555555")).identified()
            val profiles = ProfileRepository(directory, backgroundScope)
            // Point to an unreachable loopback port; startupRefresh will fail or take time, and
            // connectOnLaunch must proceed within the 4s cap rather than blocking forever.
            profiles.addSubscription(Subscription("sub", "Due", "https://127.0.0.1:1/sub", enabled = true, lastUpdatedEpochMillis = 0L))
            profiles.addNodes(listOf(node))
            val backend = Backend()
            val model = DesktopModel(backend, directory, backgroundScope)
            try {
                advanceTimeBy(4_500); runCurrent()
                assertEquals(listOf(node.id), backend.connects.map { it.nodeId })
            } finally { model.close() }
        } finally { directory.deleteRecursively() }
    }

    @Test fun startupRefreshRunsImmediatelyEvenWhenPeriodicAutoUpdateIsOffAndLastUpdateWasRecent() = runTest {
        for (portableEnabled in listOf(false, true)) {
            val directory = Files.createTempDirectory("yumi-startup-onstart-").toFile()
            val modelScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
            try {
                SettingsRepository(directory, modelScope).update {
                    it.copy(
                        deviceId = "test",
                        subscriptionAutoUpdate = false,
                        subscriptionUpdateOnStart = true,
                        subscriptionUpdateMinutes = 30,
                    )
                }
                val beforeLaunch = System.currentTimeMillis()
                // Previously skipped by STARTUP_FLOOR_MILLIS (2 min), leaving UI stuck on "2 min ago".
                val recentMillis = beforeLaunch - 90_000L
                val veryRecentMillis = beforeLaunch - 10_000L
                val enabledRecent = Subscription("sub-1", "Recent", "https://example.com/sub1", enabled = true, lastUpdatedEpochMillis = recentMillis)
                val enabledVeryRecent = Subscription("sub-2", "VeryRecent", "https://example.com/sub2", enabled = true, lastUpdatedEpochMillis = veryRecentMillis)
                val disabledSub = Subscription("sub-3", "Disabled", "https://example.com/sub3", enabled = false, lastUpdatedEpochMillis = 0L)
                val profiles = ProfileRepository(directory, modelScope)
                profiles.addSubscription(enabledRecent)
                profiles.addSubscription(enabledVeryRecent)
                profiles.addSubscription(disabledSub)

                val refreshedIds = CopyOnWriteArrayList<String>()
                var fakeNow = beforeLaunch
                val portableEnv = if (portableEnabled) {
                    PortableEnvironment(enabled = true, rootDirectory = directory, dataDirectory = directory)
                } else {
                    PortableEnvironment(enabled = false, rootDirectory = null, dataDirectory = null)
                }
                val model = DesktopModel(
                    backend = Backend(),
                    directory = directory,
                    scope = modelScope,
                    portable = portableEnv,
                    clock = { fakeNow },
                    fetchSubscription = { sub ->
                        refreshedIds += sub.id
                        val node = ProxyNode("", "Fresh ${sub.id}", "192.0.2.20", 443, ProxySettings.Vless("11111111-2222-3333-4444-555555555555"), subscriptionId = sub.id).identified()
                        SubscriptionUpdate.Success(sub, listOf(node), 1, 0)
                    },
                )
                try {
                    runCurrent()
                    assertEquals(
                        listOf("sub-1", "sub-2"),
                        refreshedIds,
                        "portable=$portableEnabled: startup refresh must run immediately for all enabled subscriptions even when periodic subscriptionAutoUpdate=false and last update < 2 min ago",
                    )
                    val updatedSubs = model.profiles.state.value.subscriptions.associateBy { it.id }
                    for (id in listOf("sub-1", "sub-2")) {
                        val updatedAt = updatedSubs[id]?.lastUpdatedEpochMillis
                        assertNotNull(updatedAt)
                        assertTrue(updatedAt >= beforeLaunch, "Expected updated timestamp >= launch time for $id")
                        assertEquals(Elapsed.JustNow, elapsedSince(updatedAt))
                    }
                    assertEquals(0L, updatedSubs["sub-3"]?.lastUpdatedEpochMillis, "Disabled subscription must not refresh")

                    // With subscriptionAutoUpdate=false, advancing past 2 hours must NOT trigger periodic refreshes.
                    fakeNow += 2 * 3_600_000L
                    advanceTimeBy(2 * 3_600_000L); runCurrent()
                    assertEquals(2, refreshedIds.size, "Periodic refresh must stay off when subscriptionAutoUpdate=false")
                } finally { model.close() }
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun periodicAutoUpdateWorksIndependentlyWhenUpdateOnStartIsDisabled() = runTest {
        val directory = Files.createTempDirectory("yumi-periodic-only-").toFile()
        try {
            SettingsRepository(directory, backgroundScope).update {
                it.copy(
                    deviceId = "test",
                    subscriptionAutoUpdate = true,
                    subscriptionUpdateOnStart = false,
                    subscriptionUpdateMinutes = 30,
                )
            }
            val startNow = System.currentTimeMillis()
            val staleSub = Subscription("sub-stale", "Stale", "https://example.com/stale", enabled = true, lastUpdatedEpochMillis = startNow - 40 * 60_000L)
            ProfileRepository(directory, backgroundScope).addSubscription(staleSub)

            val refreshedIds = CopyOnWriteArrayList<String>()
            var fakeNow = startNow
            val model = DesktopModel(
                backend = Backend(),
                directory = directory,
                scope = backgroundScope,
                clock = { fakeNow },
                fetchSubscription = { sub ->
                    refreshedIds += sub.id
                    SubscriptionUpdate.Success(sub, emptyList(), 0, 0)
                },
            )
            try {
                runCurrent()
                assertTrue(refreshedIds.isEmpty(), "subscriptionUpdateOnStart=false must not refresh immediately on launch")

                fakeNow += 60_000L
                advanceTimeBy(60_000L); runCurrent()
                assertEquals(listOf("sub-stale"), refreshedIds, "Periodic refresh must still fire when subscriptionAutoUpdate=true")
            } finally { model.close() }
        } finally { directory.deleteRecursively() }
    }
}
