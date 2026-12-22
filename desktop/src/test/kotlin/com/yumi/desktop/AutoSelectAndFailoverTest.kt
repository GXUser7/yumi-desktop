package com.yumi.desktop

import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.ProfileRepository
import com.mydrop.vpn.data.SettingsRepository
import com.mydrop.vpn.shared.R
import com.yumi.desktop.model.ProbeResultItem
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.StreamingProbeBackend
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AutoSelectAndFailoverTest {

    private class MockBackend : TunnelBackend {
        @Volatile var state = "disconnected"
        @Volatile var nodeId: String? = null
        @Volatile var connectedAt = 0L
        val connects = CopyOnWriteArrayList<String>()
        @Volatile var downloadBytes = 0L
        @Volatile var failNextConnect = false
        @Volatile var crashNextHotSwapToState: String? = null
        @Volatile var onConnect: (() -> Unit)? = null
        @Volatile var forceConnectState: String? = null

        override suspend fun request(request: ServiceRequest): ServiceStatus {
            when (request.command) {
                "connect" -> {
                    val requestedId = request.nodeId
                    onConnect?.invoke()
                    if (forceConnectState != null) {
                        state = forceConnectState!!
                        nodeId = null
                        return ServiceStatus(
                            state = state,
                            nodeId = null,
                            connectedAt = 0L,
                            error = if (state == "failed") "connect_failed" else null,
                            geoReady = true,
                        )
                    }
                    if (crashNextHotSwapToState != null && state == "connected") {
                        state = crashNextHotSwapToState!!
                        crashNextHotSwapToState = null
                        nodeId = null
                        return ServiceStatus(
                            state = state,
                            nodeId = null,
                            connectedAt = 0L,
                            download = 0L,
                            error = if (state == "failed") "core_crashed" else null,
                            geoReady = true,
                        )
                    }
                    if (failNextConnect && state == "connected") {
                        failNextConnect = false
                        return ServiceStatus(
                            state = state,
                            nodeId = nodeId,
                            connectedAt = connectedAt,
                            download = downloadBytes,
                            error = "hot_swap_failed",
                            probePort = 12345,
                            probeUser = "u",
                            probePassword = "p",
                            geoReady = true,
                        )
                    }
                    state = "connected"
                    nodeId = requestedId
                    connectedAt = connects.size.toLong() + 1L
                    if (requestedId != null) connects += requestedId
                }
                "disconnect" -> {
                    state = "disconnected"
                    nodeId = null
                }
            }
            return ServiceStatus(
                state = state,
                nodeId = nodeId,
                connectedAt = connectedAt,
                download = downloadBytes,
                probePort = if (state == "connected") 12345 else 0,
                probeUser = "u",
                probePassword = "p",
                geoReady = true,
            )
        }
    }

    private fun makeNode(
        country: String,
        label: String,
        host: String,
        protocol: Protocol = Protocol.VLESS,
        subscriptionId: String? = "sub-1",
    ): ProxyNode {
        val settings = when (protocol) {
            Protocol.TROJAN -> ProxySettings.Trojan("secret")
            Protocol.SHADOWSOCKS -> ProxySettings.Shadowsocks("aes-256-gcm", "pass")
            else -> ProxySettings.Vless("11111111-2222-3333-4444-${host.replace('.', '0').padStart(12, '0').takeLast(12)}")
        }
        return ProxyNode(
            id = "",
            name = "${WorldMap.flagOf(country)} $label",
            server = host,
            port = 443,
            settings = settings,
            subscriptionId = subscriptionId,
        ).identified()
    }

    private suspend fun TestScope.withModel(
        nodes: List<ProxyNode>,
        subscriptions: List<Subscription> = listOf(Subscription("sub-1", "Main", "https://example.com/sub")),
        settingsInit: (AppSettings) -> AppSettings = { it },
        latencies: Map<String, LatencyResult> = emptyMap(),
        measureLatency: suspend (ProxyNode, PingMode) -> LatencyResult = { node, _ ->
            LatencyResult(node.id, 50, testScheduler.currentTime + 1_000_000L)
        },
        checkTunnel: suspend (ProbeEndpoint) -> Boolean = { true },
        clock: () -> Long = { testScheduler.currentTime + 1_000_000L },
        test: suspend (DesktopModel, MockBackend) -> Unit,
    ) {
        val dir = Files.createTempDirectory("yumi-auto-failover-test-").toFile()
        val modelScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        try {
            SettingsRepository(dir, modelScope).update {
                settingsInit(it.copy(deviceId = "test", subscriptionAutoUpdate = false, subscriptionUpdateOnStart = false))
            }
            val profiles = ProfileRepository(dir, modelScope)
            subscriptions.forEach { profiles.addSubscription(it) }
            profiles.addNodes(nodes)
            if (latencies.isNotEmpty()) {
                profiles.recordLatencies(latencies.values.toList())
                profiles.flush()
            }
            val backend = MockBackend()
            val testDispatcher = backgroundScope.coroutineContext[kotlin.coroutines.ContinuationInterceptor]
                as? kotlinx.coroutines.CoroutineDispatcher ?: Dispatchers.IO
            val model = DesktopModel(
                backend = backend,
                directory = dir,
                scope = modelScope,
                measureLatency = measureLatency,
                checkTunnel = checkTunnel,
                clock = clock,
                monotonicMillis = { testScheduler.currentTime },
                sweepBudgetMillis = 5_000L,
                ioDispatcher = testDispatcher,
            )
            try {
                runCurrent()
                test(model, backend)
            } finally {
                model.close()
            }
        } finally {
            modelScope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test fun autoSelectFastestRespectsCountryAndProtocolFiltersAndFreshLatencies() = runTest {
        val now = 1_000_000L
        val nlFast = makeNode("NL", "Amsterdam", "198.51.100.1", Protocol.VLESS)
        val deTrojan = makeNode("DE", "Frankfurt", "198.51.100.2", Protocol.TROJAN)
        val deVlessSlow = makeNode("DE", "Berlin", "198.51.100.3", Protocol.VLESS)
        val deVlessFast = makeNode("DE", "Munich", "198.51.100.4", Protocol.VLESS)
        val nodes = listOf(nlFast, deTrojan, deVlessSlow, deVlessFast)

        withModel(
            nodes = nodes,
            settingsInit = {
                it.copy(
                    autoSelectFastest = true,
                    serverFilterCountries = setOf("NL"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                    serverFilterProtocols = setOf(Protocol.VLESS),
                )
            },
            latencies = mapOf(
                nlFast.id to LatencyResult(nlFast.id, 10, now),
                deTrojan.id to LatencyResult(deTrojan.id, 15, now),
                deVlessSlow.id to LatencyResult(deVlessSlow.id, 120, now),
                deVlessFast.id to LatencyResult(deVlessFast.id, 35, now),
            ),
            clock = { now },
        ) { model, backend ->
            model.profiles.selectNode(nlFast.id)
            model.toggleConnection().join()
            runCurrent()

            assertEquals(listOf(deVlessFast.id), backend.connects)
            assertEquals(deVlessFast.id, model.profiles.state.value.selectedNodeId)
        }
    }

    @Test fun autoSelectFastestRunsQuickSweepWhenLatenciesAreStaleOrMissing() = runTest {
        val now = 10_000_000L
        val stale = now - (45 * 60_000L) // older than 30m fresh window
        val deSlow = makeNode("DE", "Slow", "198.51.100.10")
        val deFast = makeNode("DE", "Fast", "198.51.100.11")
        val nlExcluded = makeNode("NL", "Excluded", "198.51.100.12")
        val probedIds = CopyOnWriteArrayList<String>()

        withModel(
            nodes = listOf(deSlow, deFast, nlExcluded),
            settingsInit = {
                it.copy(
                    autoSelectFastest = true,
                    serverFilterCountries = setOf("DE"),
                    serverFilterCountryMode = CountryFilterMode.Include,
                )
            },
            latencies = mapOf(
                deSlow.id to LatencyResult(deSlow.id, 10, stale),
                deFast.id to LatencyResult(deFast.id, 500, stale),
            ),
            measureLatency = { node, _ ->
                probedIds += node.id
                val ms = when (node.id) {
                    deFast.id -> 22
                    deSlow.id -> 190
                    else -> 5
                }
                LatencyResult(node.id, ms, now)
            },
            clock = { now },
        ) { model, backend ->
            model.profiles.selectNode(deSlow.id)
            model.toggleConnection().join()
            runCurrent()

            assertEquals(listOf(deFast.id), backend.connects)
            assertTrue(nlExcluded.id !in probedIds, "Excluded country must never be swept")
            assertTrue(deFast.id in probedIds)
        }
    }

    @Test fun autoSelectFastestRejectsWhenNoServerMatchesActiveFilters() = runTest {
        val nlTrojan = makeNode("NL", "Amsterdam", "198.51.100.20", Protocol.TROJAN)
        val deVless = makeNode("DE", "Berlin", "198.51.100.21", Protocol.VLESS)

        withModel(
            nodes = listOf(nlTrojan, deVless),
            settingsInit = {
                it.copy(
                    autoSelectFastest = true,
                    serverFilterCountries = setOf("NL"),
                    serverFilterCountryMode = CountryFilterMode.Include,
                    serverFilterProtocols = setOf(Protocol.VLESS),
                )
            },
        ) { model, backend ->
            model.toggleConnection().join()
            runCurrent()

            assertTrue(backend.connects.isEmpty(), "Should not connect when filters yield zero servers")
            assertEquals(model.strings.get(R.string.error_no_filtered_servers), model.message.value)
        }
    }

    @Test fun manualSelectNodeWhileConnectedIsNotOverriddenByAutoSelectFastest() = runTest {
        val now = 1_000_000L
        val fast = makeNode("DE", "Fast", "198.51.100.30")
        val chosen = makeNode("NL", "Chosen", "198.51.100.31")

        withModel(
            nodes = listOf(fast, chosen),
            settingsInit = { it.copy(autoSelectFastest = true) },
            latencies = mapOf(
                fast.id to LatencyResult(fast.id, 15, now),
                chosen.id to LatencyResult(chosen.id, 200, now),
            ),
            clock = { now },
        ) { model, backend ->
            model.toggleConnection().join()
            runCurrent()
            assertEquals(listOf(fast.id), backend.connects)

            // User explicitly chooses the slower server: must switch directly to it.
            model.selectNode(chosen.id).join()
            runCurrent()
            assertEquals(listOf(fast.id, chosen.id), backend.connects)
            assertEquals(chosen.id, model.status.value.nodeId)
        }
    }

    @Test fun autoFailoverSwitchesToFilteredEligibleServerRespectsCooldownAndReturnsHome() = runTest {
        val primary = makeNode("DE", "Primary", "198.51.100.40", Protocol.VLESS)
        val excludedNl = makeNode("NL", "Excluded", "198.51.100.41", Protocol.VLESS)
        val backupDe = makeNode("DE", "Backup", "198.51.100.42", Protocol.VLESS)

        var tunnelAlive = false
        var primaryRevived = false

        withModel(
            nodes = listOf(primary, excludedNl, backupDe),
            settingsInit = {
                it.copy(
                    autoFailover = true,
                    returnHome = true,
                    serverFilterCountries = setOf("NL"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                )
            },
            measureLatency = { node, _ ->
                when (node.id) {
                    primary.id -> LatencyResult(node.id, if (primaryRevived) 25 else 0, testScheduler.currentTime, failed = !primaryRevived)
                    excludedNl.id -> LatencyResult(node.id, 5, testScheduler.currentTime)
                    else -> LatencyResult(node.id, 30, testScheduler.currentTime)
                }
            },
            checkTunnel = { tunnelAlive },
        ) { model, backend ->
            model.profiles.selectNode(primary.id)
            model.toggleConnection().join()
            runCurrent()
            assertEquals(primary.id, model.status.value.nodeId)

            // First probe failed at t=0 -> shortened suspect delay (3s) -> second probe fails -> swaps to backupDe (not excludedNl!)
            advanceTimeBy(FailoverPolicy.SUSPECT_PROBE_INTERVAL_MILLIS + 100)
            runCurrent()

            assertEquals(listOf(primary.id, backupDe.id), backend.connects)
            assertEquals(backupDe.id, model.status.value.nodeId)
            assertEquals(backupDe.id, model.profiles.state.value.selectedNodeId)

            // Now backupDe also looks unreachable immediately, but cooldown (30s) must block rapid flapping.
            advanceTimeBy(FailoverPolicy.SUSPECT_PROBE_INTERVAL_MILLIS + 100)
            runCurrent()
            assertEquals(2, backend.connects.size, "Cooldown must prevent immediate bounce")

            // Now tunnel is healthy on backupDe and primary recovers -> after 5 min cooldown + 5 healthy probes, returns home!
            tunnelAlive = true
            primaryRevived = true
            advanceTimeBy(FailoverPolicy.SWITCH_COOLDOWN_MILLIS + 90_000L)
            runCurrent()

            assertEquals(listOf(primary.id, backupDe.id, primary.id), backend.connects)
            assertEquals(primary.id, model.status.value.nodeId)
        }
    }

    @Test fun autoFailoverRespectsTrafficVetoWhenDownloadBytesArrive() = runTest {
        val primary = makeNode("DE", "Primary", "198.51.100.50")
        val backup = makeNode("DE", "Backup", "198.51.100.51")

        withModel(
            nodes = listOf(primary, backup),
            settingsInit = { it.copy(autoFailover = true) },
            measureLatency = { node, _ -> LatencyResult(node.id, 30, testScheduler.currentTime) },
            checkTunnel = { false },
        ) { model, backend ->
            model.profiles.selectNode(primary.id)
            model.toggleConnection().join()
            runCurrent()

            // Simulate active download traffic arriving between probes -> vetoes the failed probe.
            backend.downloadBytes = FailoverPolicy.TRAFFIC_VETO_BYTES * 2
            advanceTimeBy(1_500)
            runCurrent()
            advanceTimeBy(FailoverPolicy.SUSPECT_PROBE_INTERVAL_MILLIS + 100)
            runCurrent()

            assertEquals(listOf(primary.id), backend.connects, "Arriving traffic must veto transient probe failure")
        }
    }

    @Test fun failedFailoverHotSwapResetsFailoverSessionWhenTunnelCrashes() = runTest {
        val primary = makeNode("DE", "Primary", "198.51.100.60", Protocol.VLESS)
        val backup = makeNode("DE", "Backup", "198.51.100.61", Protocol.VLESS)

        var tunnelAlive = false
        var primaryRevived = false

        withModel(
            nodes = listOf(primary, backup),
            settingsInit = { it.copy(autoFailover = true, returnHome = true) },
            measureLatency = { node, _ ->
                when (node.id) {
                    primary.id -> LatencyResult(node.id, if (primaryRevived) 20 else 0, testScheduler.currentTime, failed = !primaryRevived)
                    else -> LatencyResult(node.id, 30, testScheduler.currentTime)
                }
            },
            checkTunnel = { tunnelAlive },
        ) { model, backend ->
            model.profiles.selectNode(primary.id)
            model.toggleConnection().join()
            runCurrent()
            assertEquals(primary.id, model.status.value.nodeId)

            // Failover hot-swap crashes the tunnel to "failed" (nodeId = null).
            backend.crashNextHotSwapToState = "failed"
            advanceTimeBy(FailoverPolicy.SUSPECT_PROBE_INTERVAL_MILLIS + 100)
            runCurrent()
            assertEquals("failed", model.status.value.state)
            assertNull(model.status.value.nodeId)

            // User connects manually to backup while primary is healthy again.
            // If failoverHomeNode/failoverAutoChosenId leaked from the crashed swap,
            // returnHome would spuriously switch the user back to primary.
            tunnelAlive = true
            primaryRevived = true
            model.profiles.selectNode(backup.id)
            model.toggleConnection().join()
            runCurrent()
            assertEquals("connected", model.status.value.state)
            assertEquals(backup.id, model.status.value.nodeId)

            advanceTimeBy(FailoverPolicy.SWITCH_COOLDOWN_MILLIS + 90_000L)
            runCurrent()

            assertEquals(backup.id, model.status.value.nodeId, "Crashed failover swap must not leak home tracking into next connection")
            assertEquals(listOf(primary.id, backup.id), backend.connects)
        }
    }

    @Test fun autoSelectFastestShowsConnectingDuringSweepAndRestoresDisconnectedWhenFilteredOutOrCancelled() = runTest {
        val now = 10_000_000L
        val slow = makeNode("DE", "Slow", "198.51.100.70", Protocol.VLESS)
        val fast = makeNode("DE", "Fast", "198.51.100.71", Protocol.VLESS)

        val gate = CompletableDeferred<Unit>()
        val probeStarted = CompletableDeferred<Unit>()

        withModel(
            nodes = listOf(slow, fast),
            settingsInit = { it.copy(autoSelectFastest = true) },
            measureLatency = { node, _ ->
                probeStarted.complete(Unit)
                gate.await()
                LatencyResult(node.id, if (node.id == fast.id) 18 else 140, now)
            },
            clock = { now },
        ) { model, backend ->
            model.profiles.selectNode(slow.id)

            // Part 1: During the pre-connect sweep, status immediately transitions to "connecting"
            // preserving geoReady metadata so the UI shows busy state.
            val connectJob = model.toggleConnection()
            probeStarted.await()
            assertEquals("connecting", model.status.value.state)
            assertTrue(model.status.value.geoReady, "Geo metadata must be preserved while connecting")
            assertTrue(backend.connects.isEmpty(), "Backend connect must wait until sweep finishes")

            gate.complete(Unit)
            connectJob.join()
            runCurrent()
            assertEquals("connected", model.status.value.state)
            assertEquals(listOf(fast.id), backend.connects)

            // Disconnect and clear latencies to exercise the null-return recovery path.
            model.toggleConnection().join()
            runCurrent()
            assertEquals("disconnected", model.status.value.state)
        }

        // Part 2: If filters become empty while sweeping, resolveNodeForConnect returns null
        // and restores status from "connecting" back to "disconnected" (preserving geoReady).
        val deVless = makeNode("DE", "Berlin", "198.51.100.72", Protocol.VLESS)
        val nlTrojan = makeNode("NL", "Amsterdam", "198.51.100.73", Protocol.TROJAN)
        val gate2 = CompletableDeferred<Unit>()
        val started2 = CompletableDeferred<Unit>()
        val secondModel = java.util.concurrent.atomic.AtomicReference<DesktopModel?>(null)
        withModel(
            nodes = listOf(deVless, nlTrojan),
            settingsInit = { it.copy(autoSelectFastest = true) },
            measureLatency = { node, _ ->
                started2.complete(Unit)
                gate2.await()
                secondModel.get()?.settings?.update {
                    it.copy(
                        serverFilterCountries = setOf("DE"),
                        serverFilterCountryMode = CountryFilterMode.Include,
                        serverFilterProtocols = setOf(Protocol.TROJAN),
                    )
                }
                LatencyResult(node.id, 25, now)
            },
            clock = { now },
        ) { model, backend ->
            secondModel.set(model)
            val connectJob = model.toggleConnection()
            started2.await()
            assertEquals("connecting", model.status.value.state)
            gate2.complete(Unit)
            connectJob.join()
            runCurrent()

            assertEquals("disconnected", model.status.value.state)
            assertNull(model.status.value.nodeId)
            assertTrue(model.status.value.geoReady)
            assertTrue(backend.connects.isEmpty())
        }

        // Part 3: If the connect job is cancelled mid-sweep, status restores to "disconnected".
        val neverFinishes = CompletableDeferred<Unit>()
        val started3 = CompletableDeferred<Unit>()
        withModel(
            nodes = listOf(slow, fast),
            settingsInit = { it.copy(autoSelectFastest = true) },
            measureLatency = { node, _ ->
                started3.complete(Unit)
                neverFinishes.await()
                LatencyResult(node.id, 25, now)
            },
            clock = { now },
        ) { model, backend ->
            val connectJob = model.toggleConnection()
            started3.await()
            assertEquals("connecting", model.status.value.state)
            connectJob.cancel()
            connectJob.join()
            runCurrent()

            assertEquals("disconnected", model.status.value.state)
            assertNull(model.status.value.nodeId)
            assertTrue(model.status.value.geoReady)
            assertTrue(backend.connects.isEmpty())
        }
    }

    @Test fun shouldMinimizeToTrayOnCloseHonorsUserSettingAndTrayAvailability() {
        assertTrue(shouldMinimizeToTrayOnClose(minimizeToTrayOnClose = true, traySupported = true, smoke = false, trayFailed = false))
        assertFalse(shouldMinimizeToTrayOnClose(minimizeToTrayOnClose = false, traySupported = true, smoke = false, trayFailed = false))
        assertFalse(shouldMinimizeToTrayOnClose(minimizeToTrayOnClose = true, traySupported = false, smoke = false, trayFailed = false))
        assertFalse(shouldMinimizeToTrayOnClose(minimizeToTrayOnClose = true, traySupported = true, smoke = true, trayFailed = false))
        assertFalse(shouldMinimizeToTrayOnClose(minimizeToTrayOnClose = true, traySupported = true, smoke = false, trayFailed = true))
    }

    /**
     * Regression for GXUser7/yumi-desktop#5: with both autoSelectFastest and autoFailover enabled,
     * connecting on a freshly added subscription whose sweep exceeds the pre-connect budget used to
     * leave only the first wave (~8 alive + ~16 dead) measured while the middle majority stayed
     * permanently without status (`null`). Connect must still finish promptly on the fastest server
     * from wave 1, and the remaining eligible servers must finish measuring seamlessly in the
     * background so every server gets a real status (ping or unreachable).
     */
    @Test fun autoSelectFastestWithFailoverCompletesRemainingServerStatusesAfterBudgetedConnect() = runTest {
        val now = 20_000_000L
        val eligibleNodes = List(48) { idx ->
            makeNode("DE", "Server-${"%02d".format(idx)}", "198.51.100.${idx + 1}")
        }
        val excludedNl = makeNode("NL", "Excluded-NL", "198.51.101.1")
        val probedIds = CopyOnWriteArrayList<String>()

        // Wave 1 (first 16 workers): indices 0..7 respond fast (alive), indices 8..15 fail at 4_500ms,
        // and indices 16..47 take 6_000ms (> 5_000ms sweep budget) during the pre-connect sweep so they
        // get cut off by sweepBudgetMillis and MUST be finished by the background continuation sweep.
        withModel(
            nodes = eligibleNodes + excludedNl,
            settingsInit = {
                it.copy(
                    autoSelectFastest = true,
                    autoFailover = true,
                    serverFilterCountries = setOf("NL"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                    serverSort = ServerSort.Latency,
                )
            },
            measureLatency = { node, _ ->
                probedIds.add(node.id)
                val idx = eligibleNodes.indexOfFirst { it.id == node.id }
                when {
                    idx in 0..7 -> {
                        delay(100)
                        LatencyResult(node.id, 30 + idx * 5, now, failed = false)
                    }
                    idx in 8..15 -> {
                        delay(4_500)
                        LatencyResult(node.id, 0, now, failed = true)
                    }
                    idx in 16..23 -> {
                        delay(2_000)
                        LatencyResult(node.id, 60 + idx, now, failed = false)
                    }
                    else -> {
                        delay(2_000)
                        LatencyResult(node.id, 0, now, failed = true)
                    }
                }
            },
            checkTunnel = { true },
            clock = { now },
        ) { model, backend ->
            val connectJob = model.toggleConnection()
            // Advance past the 5_000ms pre-connect budget: wave 1 finishes (~16-24 nodes), connect picks
            // the fastest server from wave 1 and connects without waiting for all 48 nodes.
            advanceTimeBy(5_100)
            runCurrent()
            connectJob.join()
            assertEquals("connected", model.status.value.state)
            assertEquals(listOf(eligibleNodes[0].id), backend.connects)
            assertTrue(model.pinging.value, "Background continuation sweep must be running for unmeasured tail")
            val progress = model.pingProgress.value
            assertNotNull(progress)
            assertTrue(progress.first in 1 until 48, "Progress should continue from already-measured count, got $progress")
            assertEquals(48, progress.second)

            // Let background continuation finish measuring every remaining eligible server.
            advanceTimeBy(15_000)
            runCurrent()
            assertFalse(model.pinging.value)
            assertNull(model.pingProgress.value)

            val latencies = model.profiles.state.value.latencies
            assertTrue(excludedNl.id !in probedIds, "Excluded country must never be swept in continuation either")
            assertNull(latencies[excludedNl.id])
            val missing = eligibleNodes.filter { latencies[it.id] == null }
            assertTrue(missing.isEmpty(), "All 48 eligible servers must have a status, missing ${missing.size}")
            val sorted = ServerListHelpers.sortNodes(eligibleNodes, ServerSort.Latency, latencies)
            assertEquals(16, sorted.count { r -> latencies[r.id]?.let { !it.failed && it.millis > 0 } == true })
            assertEquals(32, sorted.count { r -> latencies[r.id]?.failed == true })
            assertEquals(0, sorted.count { latencies[it.id] == null }, "Zero servers may remain in unmeasured limbo")
        }
    }

    @Test fun autoSelectFastestWithStreamingCoreProberMeasures60ServersInSingleWave() = runBlocking {
        val dir = Files.createTempDirectory("yumi-autoselect-stream-").toFile()
        val modelScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            SettingsRepository(dir, modelScope).update {
                it.copy(
                    deviceId = "test",
                    subscriptionAutoUpdate = false,
                    subscriptionUpdateOnStart = false,
                    pingMode = PingMode.UrlTest,
                    resolveServerAddress = false,
                    autoSelectFastest = true,
                    autoFailover = true,
                )
            }
            val nodes = List(60) { idx ->
                makeNode("DE", "Stream-${"%02d".format(idx)}", "198.51.100.${idx + 1}")
            }
            val profiles = ProfileRepository(dir, modelScope)
            profiles.addSubscription(Subscription("sub-1", "Main", "https://example.com/sub"))
            profiles.addNodes(nodes)

            val streamBatchSizes = CopyOnWriteArrayList<Int>()
            val connects = CopyOnWriteArrayList<String>()
            val backend = object : StreamingProbeBackend {
                @Volatile var state = "disconnected"
                @Volatile var nodeId: String? = null
                override suspend fun request(request: ServiceRequest): ServiceStatus {
                    when (request.command) {
                        "connect" -> {
                            state = "connected"
                            nodeId = request.nodeId
                            request.nodeId?.let(connects::add)
                        }
                        "disconnect" -> {
                            state = "disconnected"
                            nodeId = null
                        }
                    }
                    return ServiceStatus(
                        state = state,
                        nodeId = nodeId,
                        connectedAt = if (state == "connected") 1L else 0L,
                        probePort = if (state == "connected") 19001 else 0,
                        probeUser = "u",
                        probePassword = "p",
                        geoReady = true,
                    )
                }

                override suspend fun probeStream(
                    request: ServiceRequest,
                    onItem: (ProbeResultItem) -> Unit,
                ): ServiceStatus {
                    val targets = request.probe!!.targets
                    streamBatchSizes.add(targets.size)
                    // 10 alive servers (fastest at index 45 — beyond old 24-node batch!), 50 dead.
                    targets.forEachIndexed { idx, target ->
                        val ms = when {
                            idx == 45 -> 12
                            idx % 6 == 0 -> 40 + idx
                            else -> -1
                        }
                        onItem(ProbeResultItem(target.id, ms))
                    }
                    return ServiceStatus(state = "ok")
                }
            }

            val model = DesktopModel(
                backend = backend,
                directory = dir,
                scope = modelScope,
                measureLatency = null, // production coreProber path
                checkTunnel = { true },
            )
            try {
                model.toggleConnection().join()
                val latencies = model.profiles.state.value.latencies
                assertEquals(listOf(60), streamBatchSizes.toList(), "All 60 targets must stream in one wave")
                assertEquals(60, latencies.size, "Every server must receive a status (alive or failed)")
                assertEquals(listOf(nodes[45].id), connects.toList(), "Fastest server beyond index 24 must be selected")
                assertEquals(nodes[45].id, model.profiles.state.value.selectedNodeId)
                assertFalse(model.pinging.value, "No leftover continuation needed when all 60 finished in wave 1")
            } finally {
                model.close()
            }
        } finally {
            modelScope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test fun backgroundContinuationAfterAutoSelectCanBeCancelledByUser() = runTest {
        val now = 30_000_000L
        val nodes = List(40) { idx ->
            makeNode("DE", "Cancel-${"%02d".format(idx)}", "198.51.102.${idx + 1}")
        }
        withModel(
            nodes = nodes,
            settingsInit = { it.copy(autoSelectFastest = true, autoFailover = true) },
            measureLatency = { node, _ ->
                val idx = nodes.indexOfFirst { it.id == node.id }
                if (idx < 8) {
                    delay(100)
                    LatencyResult(node.id, 25 + idx, now, failed = false)
                } else {
                    delay(4_500)
                    LatencyResult(node.id, 0, now, failed = true)
                }
            },
            clock = { now },
        ) { model, _ ->
            val connectJob = model.toggleConnection()
            advanceTimeBy(5_100)
            runCurrent()
            connectJob.join()
            assertEquals("connected", model.status.value.state)
            assertTrue(model.pinging.value, "Background continuation should start for remaining tail")

            model.cancelPing()
            runCurrent()
            assertFalse(model.pinging.value)
            assertNull(model.pingProgress.value)
        }
    }

    @Test fun autoSelectFastestCacheHitStillCompletesUnmeasuredAndStaleFilteredServersInBackground() = runTest {
        val now = 40_000_000L
        val freshAt = now - 60_000L
        val staleAt = now - (30 * 60_000L) - 1L
        val eligibleNodes = List(30) { idx ->
            makeNode("DE", "Cache-${"%02d".format(idx)}", "198.51.103.${idx + 1}")
        }
        val excludedNl = List(4) { idx ->
            makeNode("NL", "Excluded-${"%02d".format(idx)}", "198.51.104.${idx + 1}")
        }
        val probedIds = CopyOnWriteArrayList<String>()

        // Exact scenario reported in GXUser7/yumi-desktop#5: 1 fresh server on top, 5 fresh failed,
        // 5 stale, and 19 unmeasured in the middle.
        val initialLatencies = buildMap {
            put(eligibleNodes[0].id, LatencyResult(eligibleNodes[0].id, 35, freshAt, failed = false))
            for (i in 1..5) {
                put(eligibleNodes[i].id, LatencyResult(eligibleNodes[i].id, 0, freshAt, failed = true))
            }
            for (i in 6..10) {
                put(eligibleNodes[i].id, LatencyResult(eligibleNodes[i].id, 70 + i, staleAt, failed = false))
            }
        }

        withModel(
            nodes = eligibleNodes + excludedNl,
            settingsInit = {
                it.copy(
                    autoSelectFastest = true,
                    autoFailover = true,
                    serverFilterCountries = setOf("NL"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                    serverSort = ServerSort.Latency,
                )
            },
            latencies = initialLatencies,
            measureLatency = { node, _ ->
                probedIds.add(node.id)
                delay(50)
                val idx = eligibleNodes.indexOfFirst { it.id == node.id }
                if (idx % 3 == 0) {
                    LatencyResult(node.id, 0, now, failed = true)
                } else {
                    LatencyResult(node.id, 45 + idx, now, failed = false)
                }
            },
            checkTunnel = { true },
            clock = { now },
        ) { model, backend ->
            model.toggleConnection().join()
            runCurrent()

            assertEquals("connected", model.status.value.state)
            assertEquals(listOf(eligibleNodes[0].id), backend.connects)
            assertTrue(model.pinging.value, "Cache-hit connect must still launch background continuation for unmeasured/stale tail")
            val progress = model.pingProgress.value
            assertNotNull(progress)
            assertEquals(30, progress.second)
            assertTrue(progress.first in 6 until 30, "Progress should start from the 6 fresh servers, got $progress")

            advanceTimeBy(5_000)
            runCurrent()
            assertFalse(model.pinging.value)
            assertNull(model.pingProgress.value)

            val latencies = model.profiles.state.value.latencies
            // Every eligible server now has a fresh measurement; excluded NL servers were never probed.
            for (node in eligibleNodes) {
                val r = latencies[node.id]
                assertNotNull(r, "Server ${node.name} must have a measurement")
                assertTrue(r.measuredAtEpochMillis >= freshAt, "Stale server ${node.name} must be refreshed")
            }
            for (blocked in excludedNl) {
                assertTrue(blocked.id !in probedIds, "Excluded server must never be probed")
                assertNull(latencies[blocked.id])
            }
            // Fresh servers (0..5) must NOT be redundantly re-probed by continuation.
            for (i in 1..5) {
                assertTrue(eligibleNodes[i].id !in probedIds, "Freshly failed server $i should not be re-probed")
            }

            // Diagnostic trace lines must be recorded in App logs without leaking server IPs or URLs.
            val entries = model.logs.entries.value
            assertTrue(entries.any { it.contains("T/YumiAutoSelect: resolve: cache-hit") && it.contains("continuation=24") })
            assertTrue(entries.any { it.contains("T/YumiPing: continuation: started") })
            assertTrue(entries.any { it.contains("T/YumiPing: sweep: end") && it.contains("autoContinuation=true") })
            assertTrue(entries.none { it.contains("198.51.") }, "App logs must never leak server IP addresses")
        }
    }

    @Test fun autoSelectFastestCacheHitSkipsContinuationWhenAllFilteredServersAreFresh() = runTest {
        val now = 50_000_000L
        val exactBoundary = now - (30 * 60_000L)
        val n1 = makeNode("DE", "Fresh-1", "198.51.105.1")
        val n2 = makeNode("DE", "Fresh-2", "198.51.105.2")
        val probedIds = CopyOnWriteArrayList<String>()

        withModel(
            nodes = listOf(n1, n2),
            settingsInit = { it.copy(autoSelectFastest = true, autoFailover = true) },
            latencies = mapOf(
                n1.id to LatencyResult(n1.id, 28, exactBoundary, failed = false),
                n2.id to LatencyResult(n2.id, 0, exactBoundary, failed = true),
            ),
            measureLatency = { node, _ ->
                probedIds.add(node.id)
                LatencyResult(node.id, 10, now)
            },
            checkTunnel = { true },
            clock = { now },
        ) { model, backend ->
            model.toggleConnection().join()
            runCurrent()

            assertEquals("connected", model.status.value.state)
            assertEquals(listOf(n1.id), backend.connects)
            assertFalse(model.pinging.value, "All filtered servers are fresh; continuation must not run")
            // Only connectionProbe for n1 if any, never n2.
            assertTrue(n2.id !in probedIds)
        }
    }

    @Test fun reconcileDesktopContinuationTargetsIncludesNewlyRefreshedAndDropsRetiredNodes() {
        val now = 60_000_000L
        val freshAt = now - 10_000L
        val staleAt = now - (30 * 60_000L) - 1L

        val retired = makeNode("DE", "Retired", "198.51.106.1")
        val fresh = makeNode("DE", "Fresh", "198.51.106.2")
        val stale = makeNode("DE", "Stale", "198.51.106.3")
        val queued = makeNode("DE", "Queued", "198.51.106.4")
        val added = makeNode("DE", "Added", "198.51.106.5")

        val targets = reconcileDesktopContinuationTargets(
            queued = listOf(retired, fresh, queued, stale),
            currentFiltered = listOf(fresh, stale, queued, added),
            latencies = mapOf(
                fresh.id to LatencyResult(fresh.id, 25, freshAt, failed = false),
                stale.id to LatencyResult(stale.id, 80, staleAt, failed = false),
            ),
            nowMillis = now,
        )

        assertEquals(listOf(queued.id, stale.id, added.id), targets.map { it.id })
        assertTrue(reconcileDesktopContinuationTargets(listOf(queued), emptyList(), emptyMap(), now).isEmpty())
    }

    @Test fun disconnectCancelsAutoContinuationAndReconnectWithExpandedFilterMeasuresAllNewTargets() = runTest {
        val now = 70_000_000L
        val deNodes = List(10) { idx -> makeNode("DE", "DE-$idx", "198.51.107.${idx + 1}") }
        val nlNodes = List(5) { idx -> makeNode("NL", "NL-$idx", "198.51.108.${idx + 1}") }
        val initialLatencies = mapOf(deNodes[0].id to LatencyResult(deNodes[0].id, 22, now - 5_000L, failed = false))

        withModel(
            nodes = deNodes + nlNodes,
            settingsInit = {
                it.copy(
                    autoSelectFastest = true,
                    autoFailover = true,
                    serverFilterCountries = setOf("NL"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                )
            },
            latencies = initialLatencies,
            measureLatency = { node, _ ->
                delay(500)
                LatencyResult(node.id, 40, now, failed = false)
            },
            checkTunnel = { true },
            clock = { now },
        ) { model, _ ->
            model.toggleConnection().join()
            runCurrent()
            assertTrue(model.pinging.value, "Connect #1 should launch auto-continuation for DE tail")

            // Disconnect must cancel the running auto-continuation.
            model.toggleConnection().join()
            runCurrent()
            assertEquals("disconnected", model.status.value.state)
            assertFalse(model.pinging.value, "Disconnect must cancel active auto-continuation")
            assertTrue(model.logs.entries.value.any { it.contains("continuation: cancelled reason=disconnect") })

            // Remove Exclude NL filter and reconnect -> continuation must cover both DE tail and NL servers.
            model.clearCountryFilter()
            model.toggleConnection().join()
            runCurrent()
            assertTrue(model.pinging.value)

            advanceTimeBy(5_000)
            runCurrent()
            assertFalse(model.pinging.value)

            val latencies = model.profiles.state.value.latencies
            for (node in deNodes + nlNodes) {
                assertNotNull(latencies[node.id], "Server ${node.name} must be measured after reconnect")
            }
        }
    }

    @Test fun uiSearchAndSourceFiltersDoNotAbortRunningAutoSelectContinuation() = runTest {
        val now = 80_000_000L
        val nodes = List(20) { idx -> makeNode("DE", "Server-${"%02d".format(idx)}", "198.51.109.${idx + 1}") }
        val initialLatencies = mapOf(nodes[0].id to LatencyResult(nodes[0].id, 19, now - 5_000L, failed = false))

        withModel(
            nodes = nodes,
            settingsInit = { it.copy(autoSelectFastest = true, autoFailover = true) },
            latencies = initialLatencies,
            measureLatency = { node, _ ->
                delay(200)
                LatencyResult(node.id, 55, now, failed = false)
            },
            checkTunnel = { true },
            clock = { now },
        ) { model, _ ->
            model.toggleConnection().join()
            runCurrent()
            assertTrue(model.pinging.value)

            // Typing in search or toggling UI-only view chips must NOT cancel background auto-continuation.
            model.searchServers("Server-01")
            model.setServerAutoOnly(true)
            model.setServerSourceFilter("sub-1")
            runCurrent()
            assertTrue(model.pinging.value)

            advanceTimeBy(5_000)
            runCurrent()
            assertFalse(model.pinging.value)

            val latencies = model.profiles.state.value.latencies
            for (node in nodes) {
                assertNotNull(latencies[node.id], "Server ${node.name} must finish measuring despite search query")
            }
        }
    }

    @Test fun refreshDuringConnectTriggersContinuationWhenInitialQueueWasEmptyAndLogsNonPiiRefreshTrace() = runTest {
        val now = 90_000_000L
        val old1 = makeNode("DE", "Old-1", "198.51.110.1")
        val old2 = makeNode("DE", "Old-2", "198.51.110.2")
        val rotated1 = makeNode("DE", "Rotated-1", "198.51.110.3")
        val rotated2 = makeNode("DE", "Rotated-2", "198.51.110.4")
        val sub = Subscription("sub-1", "PrivatePanelSecretName.example", "https://secret.example/sub/token123")

        val dir = Files.createTempDirectory("yumi-refresh-race-test-").toFile()
        val modelScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        try {
            SettingsRepository(dir, modelScope).update {
                it.copy(
                    deviceId = "test",
                    autoSelectFastest = true,
                    autoFailover = true,
                    subscriptionAutoUpdate = false,
                    subscriptionUpdateOnStart = false,
                )
            }
            val profiles = ProfileRepository(dir, modelScope)
            profiles.addSubscription(sub)
            profiles.addNodes(listOf(old1, old2))
            profiles.recordLatencies(
                listOf(
                    LatencyResult(old1.id, 20, now - 5_000L, failed = false),
                    LatencyResult(old2.id, 30, now - 5_000L, failed = false),
                ),
            )
            profiles.flush()

            val backend = MockBackend()
            lateinit var modelRef: DesktopModel
            backend.onConnect = {
                // Simulate startup refresh completing mid-connectNode(), rotating in 2 new unmeasured servers.
                modelRef.profiles.applySubscriptionUpdate(
                    subscriptionId = "sub-1",
                    fetchedNodes = listOf(old1, old2, rotated1, rotated2),
                    userInfo = null,
                    remoteTitle = null,
                    webPageUrl = null,
                )
            }
            val model = DesktopModel(
                backend = backend,
                directory = dir,
                scope = modelScope,
                measureLatency = { node, _ ->
                    delay(50)
                    LatencyResult(node.id, 44, now, failed = false)
                },
                checkTunnel = { true },
                clock = { now },
                monotonicMillis = { testScheduler.currentTime },
                fetchSubscription = { s ->
                    SubscriptionUpdate.Success(
                        subscription = s,
                        nodes = listOf(old1, old2, rotated1, rotated2),
                        addedCount = 0,
                        removedCount = 0,
                    )
                },
            )
            modelRef = model
            try {
                runCurrent()
                model.toggleConnection().join()
                runCurrent()
                assertTrue(model.pinging.value, "Newly rotated servers arriving mid-connect must trigger continuation")

                advanceTimeBy(2_000)
                runCurrent()
                assertFalse(model.pinging.value)
                assertEquals(44, model.profiles.state.value.latencies[rotated1.id]?.millis)
                assertEquals(44, model.profiles.state.value.latencies[rotated2.id]?.millis)

                // Also verify refresh() logs non-PII YumiSub counts without leaking subscription name or URL.
                model.refresh(sub)
                val entries = model.logs.entries.value
                assertTrue(entries.any { it.contains("T/YumiSub: refresh: ok nodes=4") })
                assertTrue(entries.none { it.contains("PrivatePanelSecretName") || it.contains("token123") })
            } finally {
                model.close()
            }
        } finally {
            modelScope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test fun failedConnectSkipsAutoContinuationAndTracesTunnelState() = runTest {
        val now = 95_000_000L
        val n1 = makeNode("DE", "Fast-1", "198.51.111.1")
        val n2 = makeNode("DE", "Blank-2", "198.51.111.2")

        withModel(
            nodes = listOf(n1, n2),
            settingsInit = { it.copy(autoSelectFastest = true, autoFailover = true) },
            latencies = mapOf(n1.id to LatencyResult(n1.id, 25, now - 5_000L, failed = false)),
            measureLatency = { node, _ -> LatencyResult(node.id, 50, now, failed = false) },
            clock = { now },
        ) { model, backend ->
            backend.forceConnectState = "failed"
            model.toggleConnection().join()
            runCurrent()

            assertEquals("failed", model.status.value.state)
            assertFalse(model.pinging.value, "Failed connect must not launch continuation sweep")
            assertNull(model.profiles.state.value.latencies[n2.id])
            assertTrue(model.logs.entries.value.any { it.contains("continuation: skipped reason=tunnel_failed") })
        }
    }
}
