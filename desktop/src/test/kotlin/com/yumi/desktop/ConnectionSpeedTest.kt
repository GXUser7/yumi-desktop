package com.yumi.desktop

import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.SettingsRepository
import com.yumi.desktop.model.*
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionSpeedTest {
    private class ControlledBackend : TunnelBackend {
        val requests = mutableListOf<ServiceRequest>()
        var status = ServiceStatus(state = "disconnected", geoReady = true)
        var connectGate: CompletableDeferred<Unit>? = null
        var connectStarted: CompletableDeferred<Unit>? = null
        var immediate = true
        var exposeProbe = false

        override suspend fun request(request: ServiceRequest): ServiceStatus {
            requests += request
            when (request.command) {
                "connect" -> {
                    connectStarted?.complete(Unit)
                    connectGate?.await()
                    status = status.copy(
                        state = if (immediate) "connected" else "connecting",
                        nodeId = request.nodeId,
                        connectedAt = if (status.connectedAt == 0L) 100L else status.connectedAt,
                        probePort = if (exposeProbe) 19090 else 0,
                        probeUser = if (exposeProbe) "u" else "",
                        probePassword = if (exposeProbe) "p" else "",
                    )
                }
                "disconnect" -> {
                    status = status.copy(state = "disconnected", nodeId = null, killSwitch = false)
                }
            }
            return status
        }

        val connects get() = requests.filter { it.command == "connect" }
    }

    private fun testNode(index: Int) = ProxyNode(
        id = "",
        name = "Server $index",
        server = "192.0.2.${index + 1}",
        port = 443,
        settings = ProxySettings.Vless("11111111-2222-3333-4444-555555555555"),
    ).identified()

    @Test fun uiOnlySettingsAndNoOpReconnectCallsNeverBlockOnInFlightConnectOrRebuildTunnel() = runTest {
        val dir = Files.createTempDirectory("yumi-speed-ui-").toFile()
        val backend = ControlledBackend()
        SettingsRepository(dir, backgroundScope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
        val model = DesktopModel(
            backend = backend,
            directory = dir,
            scope = backgroundScope,
            measureLatency = { n, _ -> LatencyResult(n.id, 15, 1) },
            checkTunnel = { true },
            settingsApplyDebounceMillis = 60L,
        )
        try {
            val n1 = testNode(1)
            val n2 = testNode(2)
            model.profiles.addNodes(listOf(n1, n2))
            runCurrent()
            model.toggleConnection().join()
            assertEquals(1, backend.connects.size)

            // Hold a server swap in-flight inside commands lock; UI-only settings must finish immediately without waiting!
            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            backend.connectGate = gate
            backend.connectStarted = started
            val swapJob = model.selectNode(n2.id)
            started.await()

            model.changeSettings({
                it.copy(
                    themeMode = ThemeMode.Light,
                    pingMode = PingMode.Tcp,
                    settingsMode = SettingsMode.Advanced,
                    autoSelectFastest = true,
                    autoFailover = true,
                    returnHome = true,
                    failoverNodeIds = setOf(n1.id, n2.id),
                )
            }, reconnect = true).join()
            model.changeDesktop({
                it.copy(
                    liveBackdrop = false,
                    connectOnLaunch = true,
                    minimizeToTrayOnClose = false,
                )
            }, reconnect = true).join()
            assertEquals(ThemeMode.Light, model.settings.value.themeMode)
            assertTrue(model.settings.value.autoSelectFastest)
            assertTrue(model.settings.value.autoFailover)
            assertFalse(model.desktop.value.liveBackdrop)
            assertFalse(model.desktop.value.minimizeToTrayOnClose)

            gate.complete(Unit)
            swapJob.join()
            assertEquals(2, backend.connects.size, "UI-only edits even with reconnect=true must never trigger extra connects")

            // Clicking an already-selected tunnel option with reconnect=true must also be a zero-IPC no-op.
            val currentFp = model.settings.value.tlsFingerprint
            model.changeSettings({ it.copy(tlsFingerprint = currentFp) }, reconnect = true).join()
            assertEquals(2, backend.connects.size)

            // Editing fragment subfields while FragmentMode.Off must not reconnect.
            model.changeSettings({ it.copy(fragmentLength = "12-34", fragmentInterval = "2-6") }, reconnect = true).join()
            assertEquals(2, backend.connects.size)
        } finally {
            model.close()
            dir.deleteRecursively()
        }
    }

    @Test fun rapidTunnelSettingsTogglesCoalesceIntoOneConnectAndRoundTripCancelSkipsEntirely() = runTest {
        val dir = Files.createTempDirectory("yumi-speed-coalesce-").toFile()
        val backend = ControlledBackend()
        SettingsRepository(dir, backgroundScope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
        val model = DesktopModel(
            backend = backend,
            directory = dir,
            scope = backgroundScope,
            measureLatency = { n, _ -> LatencyResult(n.id, 15, 1) },
            checkTunnel = { true },
            settingsApplyDebounceMillis = 300L,
        )
        try {
            model.profiles.addNodes(listOf(testNode(1)))
            runCurrent()
            model.toggleConnection().join()
            assertEquals(1, backend.connects.size)

            // Rapid burst of 3 distinct tunnel settings -> coalesced into ONE single connect with all 3 changes.
            val j1 = model.changeSettings({ it.copy(blockAds = true) })
            val j2 = model.changeSettings({ it.copy(blockQuic = true) })
            val j3 = model.changeDesktop({ it.copy(bypassRussia = false) })
            listOf(j1, j2, j3).joinAll()

            assertEquals(2, backend.connects.size, "3 rapid settings toggles must coalesce into 1 tunnel apply")
            val applied = backend.connects.last().options!!
            assertTrue(applied.blockAds)
            assertTrue(applied.blockQuic)
            assertFalse(applied.bypassRussia)

            // Toggling A -> B -> A within the debounce window cancels out cleanly -> ZERO extra IPCs!
            val r1 = model.changeSettings({ it.copy(blockAds = false) })
            withContext(Dispatchers.Default) {
                val deadline = System.currentTimeMillis() + 2_000
                while (model.settings.value.blockAds && System.currentTimeMillis() < deadline) {
                    delay(2)
                }
            }
            assertFalse(model.settings.value.blockAds)
            val r2 = model.changeSettings({ it.copy(blockAds = true) })
            listOf(r1, r2).joinAll()
            assertTrue(model.settings.value.blockAds)
            assertEquals(2, backend.connects.size, "Toggling a setting off and right back on within debounce window must skip IPC")
        } finally {
            model.close()
            dir.deleteRecursively()
        }
    }

    @Test fun rapidServerSelectionSkipsSupersededIntermediateServers() = runTest {
        val dir = Files.createTempDirectory("yumi-speed-swap-").toFile()
        val backend = ControlledBackend()
        SettingsRepository(dir, backgroundScope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
        val model = DesktopModel(
            backend = backend,
            directory = dir,
            scope = backgroundScope,
            measureLatency = { n, _ -> LatencyResult(n.id, 15, 1) },
            checkTunnel = { true },
            settingsApplyDebounceMillis = 60L,
        )
        try {
            val nodes = (1..4).map(::testNode)
            model.profiles.addNodes(nodes)
            runCurrent()
            model.toggleConnection().join()
            assertEquals(listOf(nodes[0].id), backend.connects.map { it.nodeId })

            // Hold swap to server 2 in-flight while user clicks server 3 and then server 4.
            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            backend.connectGate = gate
            backend.connectStarted = started

            val s2 = model.selectNode(nodes[1].id)
            started.await()

            val s3 = model.selectNode(nodes[2].id)
            val s4 = model.selectNode(nodes[3].id)
            // Wait until both rapid clicks have recorded their selection before releasing the gate.
            withContext(Dispatchers.Default) {
                val deadline = System.currentTimeMillis() + 2_000
                while (model.profiles.state.value.selectedNodeId != nodes[3].id && System.currentTimeMillis() < deadline) {
                    delay(5)
                }
            }
            assertEquals(nodes[3].id, model.profiles.state.value.selectedNodeId)

            backend.connectGate = null
            backend.connectStarted = null
            gate.complete(Unit)
            listOf(s2, s3, s4).joinAll()

            // Server 3 was superseded while server 2 was in flight and must NEVER be dialed!
            val dialed = backend.connects.map { it.nodeId }
            assertEquals(listOf(nodes[0].id, nodes[1].id, nodes[3].id), dialed)
        } finally {
            model.close()
            dir.deleteRecursively()
        }
    }

    @Test fun connectingStateUsesFastTransitionPollingBelowOneSecond() = runTest {
        val dir = Files.createTempDirectory("yumi-speed-poll-").toFile()
        val backend = ControlledBackend().apply { immediate = false }
        SettingsRepository(dir, backgroundScope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
        val model = DesktopModel(
            backend = backend,
            directory = dir,
            scope = backgroundScope,
            measureLatency = { n, _ -> LatencyResult(n.id, 15, 1) },
            checkTunnel = { true },
        )
        try {
            model.profiles.addNodes(listOf(testNode(1)))
            runCurrent()
            model.toggleConnection().join()
            assertEquals("connecting", model.status.value.state)

            // Worker becomes connected shortly after launch; adaptive 60ms poll must observe it far below 1000ms.
            backend.status = backend.status.copy(state = "connected")
            advanceTimeBy(150); runCurrent()
            assertEquals("connected", model.status.value.state)
        } finally {
            model.close()
            dir.deleteRecursively()
        }
    }

    @Test fun loopbackProbeRecordsLatencyFromTunnelMonitorWithoutSpawningDuplicateCoreProbe() = runTest {
        val dir = Files.createTempDirectory("yumi-speed-monitor-").toFile()
        val backend = ControlledBackend().apply { exposeProbe = true }
        SettingsRepository(dir, backgroundScope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
        var monitorCalls = 0
        val model = DesktopModel(
            backend = backend,
            directory = dir,
            scope = backgroundScope,
            measureLatency = null, // production path
            checkTunnel = { monitorCalls++; true },
        )
        try {
            val node = testNode(1)
            model.profiles.addNodes(listOf(node))
            runCurrent()
            model.toggleConnection().join(); runCurrent()

            assertEquals("connected", model.status.value.state)
            assertEquals(ConnectionHealth.Reachable, model.connectionHealth.value)
            assertEquals(1, monitorCalls)
            assertTrue(
                backend.requests.none { it.command == "probe" },
                "Connecting with loopback probe must not launch a duplicate service probe command",
            )
            val recorded = model.profiles.state.value.latencies[node.id]
            assertNotNull(recorded)
            assertFalse(recorded.failed)
            assertTrue(recorded.millis > 0)
        } finally {
            model.close()
            dir.deleteRecursively()
        }
    }
}
