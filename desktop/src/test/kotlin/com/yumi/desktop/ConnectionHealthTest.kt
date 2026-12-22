package com.yumi.desktop

import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.ProfileRepository
import com.mydrop.vpn.data.SettingsRepository
import com.yumi.desktop.model.*
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.*
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionHealthTest {
    private class Backend : TunnelBackend {
        var state = "disconnected"
        var nodeId: String? = null
        var connects = 0
        var stableEpoch = false
        var connectGate: CompletableDeferred<Unit>? = null
        var connectStarted: CompletableDeferred<Unit>? = null
        override suspend fun request(request: ServiceRequest): ServiceStatus {
            when (request.command) {
                "connect" -> {
                    connectStarted?.complete(Unit)
                    connectGate?.await()
                    state = "connected"; nodeId = request.nodeId; connects++
                }
                "disconnect" -> { state = "disconnected"; nodeId = null }
            }
            return ServiceStatus(state = state, nodeId = nodeId, connectedAt = if (stableEpoch) 1L else connects.toLong(),
                upload = connects * 100L, download = connects * 200L,
                probePort = 12345, probeUser = "local", probePassword = "test", geoReady = true)
        }
    }

    private suspend fun TestScope.fixture(
        check: suspend (ProbeEndpoint) -> Boolean,
        test: suspend (DesktopModel, Backend) -> Unit,
    ) {
        val directory = Files.createTempDirectory("yumi-health-test-").toFile()
        SettingsRepository(directory, backgroundScope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
        ProfileRepository(directory, backgroundScope).addNodes(List(2) { index ->
            ProxyNode("", "Server $index", "192.0.2.${index + 1}", 443,
                ProxySettings.Vless("11111111-2222-3333-4444-555555555555")).identified()
        })
        val backend = Backend()
        val model = DesktopModel(backend, directory, backgroundScope,
            measureLatency = { node, _ -> LatencyResult(node.id, 20, testScheduler.currentTime) }, checkTunnel = check)
        try { test(model, backend) }
        finally { model.close(); directory.deleteRecursively() }
    }

    @Test fun listeningServerIsNotProtectedUntilTrafficWorksAndHealthRecoversWithoutReconnect() = runTest {
        var reachable = false
        var checks = 0
        fixture({ checks++; reachable }) { model, backend ->
            runCurrent()
            model.toggleConnection().join(); runCurrent()
            assertEquals("connected", model.status.value.state)
            assertEquals(ConnectionHealth.Unreachable, model.connectionHealth.value)
            assertTrue(model.profiles.state.value.latencies.values.all { !it.failed })
            advanceTimeBy(2500); runCurrent()
            assertEquals(1, checks, "One-second service polling must not restart the health monitor")
            reachable = true
            advanceTimeBy(12_501); runCurrent()
            assertEquals(ConnectionHealth.Reachable, model.connectionHealth.value)
            assertNotNull(model.activeLatency.value)
            assertFalse(model.activeLatency.value!!.failed)
            assertTrue(model.activeLatency.value!!.millis > 0)
            assertEquals(1, backend.connects, "Health recovery must not silently reconnect or switch servers")
            reachable = false
            advanceTimeBy(15_001); runCurrent()
            assertEquals(ConnectionHealth.Unreachable, model.connectionHealth.value)
        }
    }

    @Test fun aStalledHealthCheckDoesNotHoldDisconnectAndItsResultCannotLeakIntoANewServer() = runTest {
        var checks = 0
        var cancelled = false
        fixture({
            if (++checks == 1) {
                try { awaitCancellation() }
                finally { cancelled = true }
            } else true
        }) { model, _ ->
            runCurrent()
            model.toggleConnection().join(); runCurrent()
            assertEquals(ConnectionHealth.Checking, model.connectionHealth.value)
            model.toggleConnection().join(); runCurrent()
            assertTrue(cancelled)
            assertEquals(ConnectionHealth.Unchecked, model.connectionHealth.value)
            model.selectNode(model.profiles.nodes.last().id).join()
            model.toggleConnection().join(); runCurrent()
            assertEquals(ConnectionHealth.Reachable, model.connectionHealth.value)
            assertEquals(model.profiles.nodes.last().id, model.status.value.nodeId)
        }
    }

    @Test fun changingServerCancelsThePreviousCheckAndChecksTheNewTunnel() = runTest {
        var checks = 0
        fixture({
            if (++checks == 1) withContext(NonCancellable) { delay(500); false } else true
        }) { model, backend ->
            runCurrent()
            model.toggleConnection().join(); runCurrent()
            model.selectNode(model.profiles.nodes.last().id).join(); runCurrent()
            assertEquals(ConnectionHealth.Reachable, model.connectionHealth.value)
            advanceTimeBy(501); runCurrent()
            assertEquals(ConnectionHealth.Reachable, model.connectionHealth.value, "A late failure from the old server must be discarded")
            assertEquals(2, backend.connects)
        }
    }

    @Test fun hotSwapKeepsConnectedStatusTimerAndCountersWhileWaitingForTheService() = runTest {
        fixture({ true }) { model, backend ->
            backend.stableEpoch = true
            runCurrent()
            model.toggleConnection().join(); runCurrent()
            advanceTimeBy(2001); runCurrent()
            val before = model.status.value
            val history = model.trafficHistory.value
            assertTrue(history.isNotEmpty())
            val rates = mutableListOf<TrafficStats>()
            val capture = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.traffic.collect { rates += it } }
            backend.connectGate = CompletableDeferred()
            backend.connectStarted = CompletableDeferred()
            val change = model.selectNode(model.profiles.nodes.last().id)
            backend.connectStarted!!.await()
            assertTrue(model.switching.value)
            assertEquals("connected", model.status.value.state)
            assertEquals(before.connectedAt, model.status.value.connectedAt)
            assertEquals(before.upload, model.status.value.upload)
            assertEquals(before.download, model.status.value.download)
            assertTrue(model.trafficHistory.value.size >= history.size, "A pending server switch must not clear the chart")
            backend.connectGate!!.complete(Unit)
            change.join(); runCurrent()
            assertFalse(model.switching.value)
            assertEquals("connected", model.status.value.state)
            assertEquals(before.connectedAt, model.status.value.connectedAt)
            assertEquals(200L, model.status.value.upload)
            assertEquals(400L, model.status.value.download)
            assertTrue(rates.any { it.uploadBytesPerSecond == 100L && it.downloadBytesPerSecond == 200L })
            capture.cancel()
        }
    }

    @Test fun steadyTunnelMonitorHeartbeatsUpdateActiveLatencyWithoutRewritingProfilesEvery15Seconds() = runTest {
        val directory = Files.createTempDirectory("yumi-monitor-persist-test-").toFile()
        val modelScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        try {
            SettingsRepository(directory, modelScope).update {
                it.copy(deviceId = "test", mtu = 1500, subscriptionAutoUpdate = false, subscriptionUpdateOnStart = false)
            }
            val node = ProxyNode(
                "", "Server 0", "192.0.2.10", 443,
                ProxySettings.Vless("11111111-2222-3333-4444-555555555555"),
            ).identified()
            ProfileRepository(directory, modelScope).addNodes(listOf(node))

            val backend = Backend()
            var checks = 0
            val baseTime = 1_000_000L
            val testDispatcher = backgroundScope.coroutineContext[kotlin.coroutines.ContinuationInterceptor]
                as? CoroutineDispatcher ?: Dispatchers.IO
            // Pass measureLatency = null so DesktopModel uses the production tunnelMonitor persistence path
            // (!runSeparateEndpointProbe) instead of skipping it.
            val model = DesktopModel(
                backend = backend,
                directory = directory,
                scope = modelScope,
                measureLatency = null,
                checkTunnel = {
                    checks++
                    true
                },
                clock = { baseTime + testScheduler.currentTime },
                monotonicMillis = { testScheduler.currentTime },
                ioDispatcher = testDispatcher,
            )
            try {
                runCurrent()
                model.toggleConnection().join()
                runCurrent()

                assertEquals(1, checks)
                assertEquals(ConnectionHealth.Reachable, model.connectionHealth.value)
                assertNotNull(model.activeLatency.value)
                assertFalse(model.activeLatency.value!!.failed)
                val initialRecorded = model.profiles.state.value.latencies[node.id]
                assertNotNull(initialRecorded, "First heartbeat must persist initial latency for an unmeasured node")
                assertFalse(initialRecorded.failed)

                var profileUpdates = 0
                val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    var seenInitial = false
                    model.profiles.state.collect {
                        if (seenInitial) profileUpdates++ else seenInitial = true
                    }
                }

                // 4 minutes = 16 additional 15-second heartbeats: all must keep activeLatency fresh
                // while emitting ZERO profile state updates / profiles.json rewrites.
                advanceTimeBy(4 * 60_000L)
                runCurrent()
                assertTrue(checks >= 16, "Expected >=16 heartbeats in 4 minutes, got $checks")
                assertEquals(0, profileUpdates, "Steady 15s heartbeats must not rewrite profiles.json or emit ProfileState")
                assertEquals(
                    initialRecorded.measuredAtEpochMillis,
                    model.profiles.state.value.latencies[node.id]!!.measuredAtEpochMillis,
                )

                // Crossing the 5-minute threshold refreshes the persisted latency exactly once.
                advanceTimeBy(90_000L)
                runCurrent()
                assertEquals(1, profileUpdates, "Latency should persist once after the 5-minute interval elapses")
                assertTrue(
                    model.profiles.state.value.latencies[node.id]!!.measuredAtEpochMillis >
                        initialRecorded.measuredAtEpochMillis,
                )

                collector.cancel()
            } finally {
                model.close()
            }
        } finally {
            modelScope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test fun shouldPersistMonitorLatencyHandlesMissingRecoveryIntervalAndClockSkew() {
        val now = 10_000_000L
        assertTrue(shouldPersistMonitorLatency(existing = null, nowMillis = now))
        assertTrue(shouldPersistMonitorLatency(LatencyResult("n", 0, now - 1_000L, failed = true), nowMillis = now, failed = false))
        assertTrue(shouldPersistMonitorLatency(LatencyResult("n", 25, now - 1_000L, failed = false), nowMillis = now, failed = true))
        assertFalse(shouldPersistMonitorLatency(LatencyResult("n", 0, now - 15_000L, failed = true), nowMillis = now, failed = true))
        assertTrue(shouldPersistMonitorLatency(LatencyResult("n", 0, now - 15_000L, failed = false), nowMillis = now, failed = false))
        assertFalse(shouldPersistMonitorLatency(LatencyResult("n", 40, now - 15_000L, failed = false), nowMillis = now))
        assertFalse(shouldPersistMonitorLatency(LatencyResult("n", 40, now - (MONITOR_LATENCY_PERSIST_INTERVAL_MILLIS - 1L), failed = false), nowMillis = now))
        assertTrue(shouldPersistMonitorLatency(LatencyResult("n", 40, now - MONITOR_LATENCY_PERSIST_INTERVAL_MILLIS, failed = false), nowMillis = now))
        assertTrue(shouldPersistMonitorLatency(LatencyResult("n", 40, now + 5_000L, failed = false), nowMillis = now))
    }
}
