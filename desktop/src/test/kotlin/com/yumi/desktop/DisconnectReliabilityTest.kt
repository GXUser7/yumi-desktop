package com.yumi.desktop

import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.ProfileRepository
import com.mydrop.vpn.data.SettingsRepository
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.TunnelBackend
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DisconnectReliabilityTest {

    private fun testNode(idLabel: String = "Frankfurt", host: String = "198.51.100.10"): ProxyNode = ProxyNode(
        id = "",
        name = "${WorldMap.flagOf("DE")} $idLabel",
        server = host,
        port = 443,
        settings = ProxySettings.Vless("11111111-2222-3333-4444-555555555555"),
        subscriptionId = "sub-1",
    ).identified()

    private suspend fun TestScope.withModel(
        backend: TunnelBackend,
        nodes: List<ProxyNode> = listOf(testNode()),
        settingsInit: (AppSettings) -> AppSettings = { it },
        measureLatency: suspend (ProxyNode, PingMode) -> LatencyResult = { node, _ ->
            LatencyResult(node.id, 30, 1_000_000L)
        },
        test: suspend (DesktopModel) -> Unit,
    ) {
        val dir = Files.createTempDirectory("yumi-disconnect-test-").toFile()
        val modelScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        try {
            SettingsRepository(dir, modelScope).update {
                settingsInit(it.copy(deviceId = "test", subscriptionAutoUpdate = false, subscriptionUpdateOnStart = false))
            }
            val profiles = ProfileRepository(dir, modelScope)
            profiles.addSubscription(Subscription("sub-1", "Main", "https://example.com/sub"))
            profiles.addNodes(nodes)
            val model = DesktopModel(
                backend = backend,
                directory = dir,
                scope = modelScope,
                measureLatency = measureLatency,
                checkTunnel = { true },
                clock = { testScheduler.currentTime + 1_000_000L },
                monotonicMillis = { testScheduler.currentTime },
                sweepBudgetMillis = 5_000L,
            )
            try {
                runCurrent()
                test(model)
            } finally {
                model.close()
            }
        } finally {
            modelScope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `disconnect sets disconnecting eagerly and duplicate click never reconnects`() = runTest {
        val disconnectEntered = CompletableDeferred<Unit>()
        val releaseDisconnect = CompletableDeferred<Unit>()
        val connects = AtomicInteger(0)
        val disconnects = AtomicInteger(0)

        val backend = object : TunnelBackend {
            @Volatile var state = "connected"
            @Volatile var nodeId: String? = "n1"
            override suspend fun request(request: ServiceRequest): ServiceStatus {
                when (request.command) {
                    "connect" -> {
                        connects.incrementAndGet()
                        state = "connected"
                        nodeId = request.nodeId
                    }
                    "disconnect" -> {
                        disconnects.incrementAndGet()
                        disconnectEntered.complete(Unit)
                        releaseDisconnect.await()
                        state = "disconnected"
                        nodeId = null
                    }
                }
                return ServiceStatus(state = state, nodeId = nodeId, connectedAt = 1L, geoReady = true)
            }
        }

        withModel(backend) { model ->
            assertEquals("connected", model.status.value.state)

            val first = model.toggleConnection()
            // UI must move to "disconnecting" immediately without waiting for IPC completion.
            assertEquals("disconnecting", model.status.value.state)

            disconnectEntered.await()
            // Rapid second click while disconnect is still in flight must NOT queue a reconnect.
            val second = model.toggleConnection()
            assertEquals("disconnecting", model.status.value.state)

            releaseDisconnect.complete(Unit)
            first.join()
            second.join()

            assertEquals("disconnected", model.status.value.state)
            assertEquals(1, disconnects.get())
            assertEquals(0, connects.get(), "duplicate click while disconnecting triggered reconnect")
        }
    }

    @Test
    fun `stale status poll in flight cannot revert eager disconnecting state`() = runTest {
        val statusPollEntered = CompletableDeferred<Unit>()
        val releaseStatusPoll = CompletableDeferred<Unit>()
        val statusPolls = AtomicInteger(0)

        val backend = object : TunnelBackend {
            @Volatile var state = "connected"
            override suspend fun request(request: ServiceRequest): ServiceStatus {
                when (request.command) {
                    "status" -> {
                        val n = statusPolls.incrementAndGet()
                        if (n == 2) {
                            statusPollEntered.complete(Unit)
                            releaseStatusPoll.await()
                        }
                    }
                    "disconnect" -> {
                        state = "disconnected"
                    }
                }
                return ServiceStatus(state = state, nodeId = if (state == "connected") "n1" else null, connectedAt = 1L, geoReady = true)
            }
        }

        withModel(backend) { model ->
            assertEquals("connected", model.status.value.state)
            // Trigger the 2nd status poll and hold it mid-flight.
            advanceTimeBy(1_001L)
            statusPollEntered.await()

            val disconnectJob = model.toggleConnection()
            assertEquals("disconnecting", model.status.value.state)

            // Release the stale "connected" status poll: it must not overwrite "disconnecting".
            releaseStatusPoll.complete(Unit)
            disconnectJob.join()
            assertEquals("disconnected", model.status.value.state)
        }
    }

    @Test
    fun `disconnect mid Wave 1 auto-select sweep cancels sweep immediately without connecting`() = runTest {
        val sweepStarted = CompletableDeferred<Unit>()
        val commandsSeen = CopyOnWriteArrayList<String>()
        val backend = object : TunnelBackend {
            @Volatile var state = "disconnected"
            override suspend fun request(request: ServiceRequest): ServiceStatus {
                commandsSeen += request.command
                when (request.command) {
                    "connect" -> state = "connected"
                    "disconnect" -> state = "disconnected"
                }
                return ServiceStatus(state = state, geoReady = true)
            }
        }
        val nodes = listOf(
            testNode("Frankfurt", "198.51.100.1"),
            testNode("Amsterdam", "198.51.100.2"),
        )

        withModel(
            backend = backend,
            nodes = nodes,
            settingsInit = { it.copy(autoSelectFastest = true) },
            measureLatency = { node, _ ->
                sweepStarted.complete(Unit)
                delay(10_000L)
                LatencyResult(node.id, 40, 1_000_000L)
            },
        ) { model ->
            val connectJob = model.toggleConnection()
            sweepStarted.await()
            assertEquals("connecting", model.status.value.state)

            // User taps Disconnect while Wave 1 is still probing: must abort sweep immediately.
            val disconnectJob = model.toggleConnection()
            assertEquals("disconnecting", model.status.value.state)
            connectJob.join()
            disconnectJob.join()

            assertEquals("disconnected", model.status.value.state)
            assertTrue("connect" !in commandsSeen, "cancelled Wave 1 sweep still sent connect: $commandsSeen")
            assertTrue("disconnect" in commandsSeen, "expected disconnect command: $commandsSeen")
        }
    }

    @Test
    fun `disconnect mid slow server switch cancels switch immediately and disconnects cleanly`() = runTest {
        val switchEntered = CompletableDeferred<Unit>()
        val switchCancelled = CompletableDeferred<Unit>()
        val disconnects = AtomicInteger(0)
        val node1 = testNode("Frankfurt", "198.51.100.1")
        val node2 = testNode("Amsterdam", "198.51.100.2")

        val backend = object : TunnelBackend {
            @Volatile var state = "connected"
            @Volatile var activeId: String? = node1.id
            override suspend fun request(request: ServiceRequest): ServiceStatus {
                when (request.command) {
                    "connect" -> {
                        switchEntered.complete(Unit)
                        try {
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            switchCancelled.complete(Unit)
                        }
                    }
                    "disconnect" -> {
                        disconnects.incrementAndGet()
                        state = "disconnected"
                        activeId = null
                    }
                }
                return ServiceStatus(state = state, nodeId = activeId, connectedAt = 1L, geoReady = true)
            }
        }

        withModel(backend = backend, nodes = listOf(node1, node2)) { model ->
            assertEquals("connected", model.status.value.state)
            val switchJob = model.selectNode(node2.id)
            switchEntered.await()

            val disconnectJob = model.toggleConnection()
            assertEquals("disconnecting", model.status.value.state)

            switchCancelled.await()
            switchJob.join()
            disconnectJob.join()

            assertEquals("disconnected", model.status.value.state)
            assertEquals(1, disconnects.get())
            assertEquals(false, model.switching.value)
        }
    }

    @Test
    fun `disconnect recovers from IPC failure instead of sticking in disconnecting`() = runTest {
        val statusAfterFailure = CompletableDeferred<Unit>()
        val failedOnce = AtomicInteger(0)

        val backend = object : TunnelBackend {
            @Volatile var state = "connected"
            override suspend fun request(request: ServiceRequest): ServiceStatus {
                when (request.command) {
                    "disconnect" -> {
                        if (failedOnce.incrementAndGet() == 1) {
                            throw IllegalStateException("pipe broken")
                        }
                        state = "disconnected"
                    }
                    "status" -> {
                        if (failedOnce.get() > 0) {
                            statusAfterFailure.complete(Unit)
                        }
                    }
                }
                return ServiceStatus(state = state, nodeId = if (state == "connected") "n1" else null, connectedAt = 1L, geoReady = true)
            }
        }

        withModel(backend) { model ->
            assertEquals("connected", model.status.value.state)

            val failedDisconnect = model.toggleConnection()
            assertEquals("disconnecting", model.status.value.state)
            failedDisconnect.join()

            // statusJob must wake immediately after disconnect error and reconcile the real state
            // so the user can retry Disconnect instead of being stuck on a disabled button.
            statusAfterFailure.await()
            runCurrent()
            assertEquals("connected", model.status.value.state)

            val retryDisconnect = model.toggleConnection()
            retryDisconnect.join()
            assertEquals("disconnected", model.status.value.state)
        }
    }
}
