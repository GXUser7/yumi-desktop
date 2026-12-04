package com.yumi.desktop

import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.ProfileRepository
import com.mydrop.vpn.data.SettingsRepository
import com.mydrop.vpn.shared.R
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AutoSelectAndFailoverTest {

    private class MockBackend : TunnelBackend {
        var state = "disconnected"
        var nodeId: String? = null
        var connectedAt = 0L
        var connects = mutableListOf<String>()
        var downloadBytes = 0L
        var failNextConnect = false
        var crashNextHotSwapToState: String? = null

        override suspend fun request(request: ServiceRequest): ServiceStatus {
            when (request.command) {
                "connect" -> {
                    val requestedId = request.nodeId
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
                settingsInit(it.copy(deviceId = "test", subscriptionAutoUpdate = false))
            }
            val profiles = ProfileRepository(dir, modelScope)
            subscriptions.forEach { profiles.addSubscription(it) }
            profiles.addNodes(nodes)
            if (latencies.isNotEmpty()) {
                profiles.recordLatencies(latencies.values.toList())
                profiles.flush()
            }
            val backend = MockBackend()
            val model = DesktopModel(
                backend = backend,
                directory = dir,
                scope = modelScope,
                measureLatency = measureLatency,
                checkTunnel = checkTunnel,
                clock = clock,
                monotonicMillis = { testScheduler.currentTime },
                sweepBudgetMillis = 5_000L,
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
        val probedIds = mutableListOf<String>()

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
}
