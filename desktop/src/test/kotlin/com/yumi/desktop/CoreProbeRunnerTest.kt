package com.yumi.desktop

import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.yumi.desktop.model.ConnectRequestFactory
import com.yumi.desktop.model.DesktopSettings
import com.yumi.desktop.model.ProbeResultItem
import com.yumi.desktop.model.ProbeSpec
import com.yumi.desktop.model.ProbeTargetSpec
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.TunnelBackend
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreProbeRunnerTest {

    private fun dummyTarget(id: String) = ProbeTargetSpec(
        id = id,
        outbound = buildJsonObject {
            put("protocol", "http")
        },
    )

    private fun dummySpec(count: Int) = ProbeSpec(
        targets = List(count) { i -> dummyTarget("node-$i") },
        probeUrl = "http://cp.cloudflare.com/generate_204",
        timeoutMillis = 5_000,
        concurrency = 8,
        resolveServerAddress = false,
    )

    @Test fun splitsLargeSubscriptionIntoBoundedBatchesAndStreamsEveryNode() = runBlocking {
        val spec = dummySpec(610)
        val batches = splitProbeBatches(spec)
        assertTrue(batches.size >= 26, "610 targets must split into bounded chunks, got ${batches.size}")
        assertTrue(batches.all { it.targets.size in 1..PROBE_BATCH_MAX_TARGETS })
        assertEquals(610, batches.sumOf { it.targets.size })

        val seenBatchSizes = CopyOnWriteArrayList<Int>()
        val results = LinkedHashMap<String, Int?>()

        runCoreProbeBatches(
            spec = spec,
            requestIpc = { req ->
                val targets = req.probe!!.targets
                seenBatchSizes.add(targets.size)
                assertTrue(targets.size <= 512, "IPC chunk exceeded service 512-target cap")
                ServiceStatus(
                    state = "disconnected",
                    probeResults = targets.mapIndexed { idx, t -> ProbeResultItem(t.id, 15 + idx) },
                )
            },
            cliRunner = null,
            onResult = { id, ms -> results[id] = ms },
        )

        assertEquals(610, results.size)
        assertTrue(results.values.all { it != null && it > 0 })
        assertTrue(seenBatchSizes.all { it <= PROBE_BATCH_MAX_TARGETS })
    }

    @Test fun bisectsPoisonTargetRejectedByIpcValidationWithoutFailingHealthyPeers() = runBlocking {
        val spec = dummySpec(10)
        val poisonId = "node-4"
        val results = LinkedHashMap<String, Int?>()

        runCoreProbeBatches(
            spec = spec,
            requestIpc = { req ->
                val targets = req.probe!!.targets
                if (targets.any { it.id == poisonId }) {
                    ServiceStatus(state = "failed", error = "forbidden_field")
                } else {
                    ServiceStatus(
                        state = "disconnected",
                        probeResults = targets.map { ProbeResultItem(it.id, 37) },
                    )
                }
            },
            cliRunner = null,
            onResult = { id, ms -> results[id] = ms },
        )

        assertEquals(10, results.size)
        assertNull(results[poisonId], "poison target should fail individually")
        for (i in 0 until 10) {
            if ("node-$i" != poisonId) {
                assertEquals(37, results["node-$i"], "healthy peer node-$i must survive poison sibling")
            }
        }
    }

    @Test fun fallsBackToCliOnceWhenServiceUnavailableAndBisectsCliValidationErrors() = runBlocking {
        val spec = dummySpec(50)
        var ipcCalls = 0
        val poisonId = "node-31"
        val results = LinkedHashMap<String, Int?>()

        runCoreProbeBatches(
            spec = spec,
            requestIpc = {
                ipcCalls++
                ServiceStatus(state = "unavailable", error = "service_missing")
            },
            cliRunner = { chunk ->
                if (chunk.targets.any { it.id == poisonId }) {
                    ProbeCliOutcome.ValidationError
                } else {
                    ProbeCliOutcome.Results(chunk.targets.map { ProbeResultItem(it.id, 61) })
                }
            },
            onResult = { id, ms -> results[id] = ms },
        )

        assertEquals(1, ipcCalls, "unavailable service should not be retried on every chunk")
        assertEquals(50, results.size)
        assertNull(results[poisonId])
        assertEquals(49, results.values.count { it == 61 })
    }

    @Test fun parseProbeCliOutputHandlesPureJsonAndRecoversFromXrayLogPrefix() {
        val pure = """[{"id":"a","millis":42},{"id":"b","millis":-1}]"""
        assertEquals(
            listOf(ProbeResultItem("a", 42), ProbeResultItem("b", -1)),
            parseProbeCliOutput(pure),
        )

        val prefixed = """
            2026/12/02 22:42:58.007202 [Warning] core: Xray 26.7.28 started
            2026/12/02 22:42:58.008327 [Info] transport/internet/tcp: dialing TCP to tcp:1.2.3.4:443
            [{"id":"ok","millis":88}]
        """.trimIndent()
        assertEquals(
            listOf(ProbeResultItem("ok", 88)),
            parseProbeCliOutput(prefixed),
        )
        assertNull(parseProbeCliOutput("   "))
        assertNull(parseProbeCliOutput("2026/12/02 [Warning] only logs"))
    }

    @Test fun classifyProbeCliFailureBisectsOnlyPerTargetValidationErrors() {
        assertEquals(ProbeCliOutcome.ValidationError, classifyProbeCliFailure("forbidden_field\n"))
        assertEquals(ProbeCliOutcome.ValidationError, classifyProbeCliFailure("  invalid_outbound\r\nextra"))
        assertEquals(ProbeCliOutcome.ValidationError, classifyProbeCliFailure("unsupported_protocol"))
        assertEquals(ProbeCliOutcome.ValidationError, classifyProbeCliFailure("invalid_fragment"))

        // Global errors (probe URL / DoH / adapter / timeout / empty stderr) must NOT trigger bisection storms.
        assertEquals(ProbeCliOutcome.UnavailableOrTimedOut, classifyProbeCliFailure("invalid_probe_url\n"))
        assertEquals(ProbeCliOutcome.UnavailableOrTimedOut, classifyProbeCliFailure("invalid_dns\n"))
        assertEquals(ProbeCliOutcome.UnavailableOrTimedOut, classifyProbeCliFailure("invalid_adapter\n"))
        assertEquals(ProbeCliOutcome.UnavailableOrTimedOut, classifyProbeCliFailure("context deadline exceeded\n"))
        assertEquals(ProbeCliOutcome.UnavailableOrTimedOut, classifyProbeCliFailure(""))
    }

    @Test fun buildProbeSpecSanitizesInvalidResolveDohUrl() {
        val node = ProxyNode(
            id = "srv-doh",
            name = "Server",
            server = "198.51.100.10",
            port = 443,
            settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-000000000001"),
        )
        val badSpec = ConnectRequestFactory.buildProbeSpec(
            nodes = listOf(node),
            settings = AppSettings(pingMode = PingMode.UrlTest, resolveDohUrl = "  http://127.0.0.1/dns-query  "),
            desktop = DesktopSettings(),
            timeoutMillis = 5_000,
        )
        assertEquals("", badSpec.resolveDohUrl, "invalid/loopback DoH URL must fall back to service default")

        val goodSpec = ConnectRequestFactory.buildProbeSpec(
            nodes = listOf(node),
            settings = AppSettings(pingMode = PingMode.UrlTest, resolveDohUrl = "  https://8.8.8.8/dns-query  "),
            desktop = DesktopSettings(),
            timeoutMillis = 5_000,
        )
        assertEquals("https://8.8.8.8/dns-query", goodSpec.resolveDohUrl)
    }

    @Test fun desktopModelUrlTestPings601ServersViaBatchedServiceIpc() = runBlocking {
        val directory = Files.createTempDirectory("yumi-urltest-601-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val nodes = List(601) { idx ->
                ProxyNode(
                    id = "srv-$idx",
                    name = "Server $idx",
                    server = "198.51.100.${(idx % 250) + 1}",
                    port = 443 + (idx / 250),
                    settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-${"%012d".format(idx + 1)}"),
                )
            }

            val probeCalls = CopyOnWriteArrayList<Int>()
            val backend = object : TunnelBackend {
                override suspend fun request(request: ServiceRequest): ServiceStatus {
                    if (request.command == "probe") {
                        val targets = request.probe!!.targets
                        probeCalls.add(targets.size)
                        // Enforce the real service limit (<= 512 targets per frame).
                        if (targets.size > 512) {
                            return ServiceStatus(state = "failed", error = "invalid_probe")
                        }
                        return ServiceStatus(
                            state = "disconnected",
                            probeResults = targets.map { ProbeResultItem(it.id, 45) },
                        )
                    }
                    return ServiceStatus(state = "disconnected", geoReady = true)
                }
            }

            val model = DesktopModel(backend, directory, scope, checkTunnel = { true })
            try {
                model.settings.update {
                    it.copy(
                        deviceId = "test",
                        subscriptionAutoUpdate = false,
                        pingMode = PingMode.UrlTest,
                        resolveServerAddress = false,
                    )
                }
                model.profiles.addNodes(nodes)
                model.ping()
                val deadline = System.currentTimeMillis() + 15_000L
                while (
                    (model.profiles.state.value.latencies.size < 601 || model.pinging.value) &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(25)
                }
                val latencies = model.profiles.state.value.latencies
                assertEquals(601, latencies.size, "all 601 servers must receive URL-test results")
                assertTrue(latencies.values.all { !it.failed && it.millis == 45 })
                assertTrue(probeCalls.isNotEmpty() && probeCalls.all { it in 1..PROBE_BATCH_MAX_TARGETS })
                assertNotNull(ConnectRequestFactory.buildProbeSpec(nodes.take(1), AppSettings(pingMode = PingMode.UrlTest), DesktopSettings(), 5_000))
                assertFalse(model.pinging.value)
            } finally {
                model.close()
            }
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test fun streamingIpcSendsLargeBatchWithout24NodeWallAndPreservesPartialResultsOnCancel() = runBlocking {
        val spec = dummySpec(60).copy(concurrency = 48)
        val seenBatchSizes = CopyOnWriteArrayList<Int>()
        val results = LinkedHashMap<String, Int?>()
        val fastDone = CompletableDeferred<Unit>()

        withTimeoutOrNull(400) {
            runCoreProbeStream(
                spec = spec,
                streamIpc = { req, onItem ->
                    val targets = req.probe!!.targets
                    seenBatchSizes.add(targets.size)
                    // Emit first 10 alive immediately, then hang as if the remaining 50 are slow/dead.
                    targets.take(10).forEachIndexed { idx, target ->
                        onItem(ProbeResultItem(target.id, 20 + idx))
                    }
                    fastDone.complete(Unit)
                    awaitCancellation()
                },
                requestIpc = { error("batched IPC must not be called when streamIpc works") },
                cliStreamRunner = null,
                cliRunner = null,
                onResult = { id, ms -> results[id] = ms },
            )
        }

        assertTrue(fastDone.isCompleted)
        assertEquals(listOf(60), seenBatchSizes.toList(), "60 targets must run in one streaming wave, not 24-node chunks")
        assertEquals(10, results.size, "only the 10 streamed targets should be recorded on cancel; unprobed must not be marked dead")
        assertTrue(results.values.all { it != null && it >= 20 })
    }

    @Test fun streamingIpcBisectsValidationErrorsAndFallsBackOnUnknownCommandOrPortableIdle() = runBlocking {
        // 1. Bisect validation error in streamIpc without failing healthy siblings.
        val spec1 = dummySpec(10)
        val poisonId = "node-7"
        val res1 = LinkedHashMap<String, Int?>()
        runCoreProbeStream(
            spec = spec1,
            streamIpc = { req, onItem ->
                val targets = req.probe!!.targets
                if (targets.any { it.id == poisonId }) {
                    ServiceStatus(state = "failed", error = "forbidden_field")
                } else {
                    targets.forEach { onItem(ProbeResultItem(it.id, 31)) }
                    ServiceStatus(state = "ok")
                }
            },
            requestIpc = { error("fallback not expected") },
            cliStreamRunner = null,
            cliRunner = null,
            onResult = { id, ms -> res1[id] = ms },
        )
        assertEquals(10, res1.size)
        assertNull(res1[poisonId])
        assertEquals(9, res1.values.count { it == 31 })

        // 2. Older service returning unknown_command for probe_stream falls back cleanly to batched probe IPC.
        val spec2 = dummySpec(30)
        var streamCalls = 0
        var batchedCalls = 0
        val res2 = LinkedHashMap<String, Int?>()
        runCoreProbeStream(
            spec = spec2,
            streamIpc = { _, _ ->
                streamCalls++
                ServiceStatus(state = "failed", error = "unknown_command")
            },
            requestIpc = { req ->
                batchedCalls++
                ServiceStatus(
                    state = "disconnected",
                    probeResults = req.probe!!.targets.map { ProbeResultItem(it.id, 44) },
                )
            },
            cliStreamRunner = null,
            cliRunner = null,
            onResult = { id, ms -> res2[id] = ms },
        )
        assertEquals(1, streamCalls)
        assertEquals(2, batchedCalls, "30 targets split into 24+6 on legacy batched IPC fallback")
        assertEquals(30, res2.size)
        assertTrue(res2.values.all { it == 44 })

        // 3. Portable idleStatus (disconnected, error = null) switches straight to streaming CLI without retrying IPC.
        val spec3 = dummySpec(300)
        var portableStreamIpcCalls = 0
        var cliStreamCalls = 0
        val res3 = LinkedHashMap<String, Int?>()
        runCoreProbeStream(
            spec = spec3,
            streamIpc = { _, _ ->
                portableStreamIpcCalls++
                ServiceStatus(state = "disconnected", mode = "portable")
            },
            requestIpc = { error("batched IPC must be skipped when portable backend is idle") },
            cliStreamRunner = { chunk, onItem ->
                cliStreamCalls++
                chunk.targets.forEach { onItem(ProbeResultItem(it.id, 52)) }
                ProbeStreamOutcome.Completed
            },
            cliRunner = null,
            onResult = { id, ms -> res3[id] = ms },
        )
        assertEquals(1, portableStreamIpcCalls, "portable idle IPC must not be retried on every batch")
        assertEquals(2, cliStreamCalls, "300 targets split into 256+44 streaming CLI calls")
        assertEquals(300, res3.size)
        assertTrue(res3.values.all { it == 52 })
    }

    @Test fun coreProbeStreamEmitsFallbackAndCompletionTracesAndLogRepositoryRedactsUrls() = runBlocking {
        val traces = CopyOnWriteArrayList<String>()
        val results = LinkedHashMap<String, Int?>()
        runCoreProbeStream(
            spec = dummySpec(4),
            streamIpc = { _, _ -> ServiceStatus(state = "failed", error = "unknown_command") },
            requestIpc = { req ->
                ServiceStatus(
                    state = "disconnected",
                    probeResults = req.probe!!.targets.mapIndexed { idx, t ->
                        ProbeResultItem(t.id, if (idx == 0) 29 else -1)
                    },
                )
            },
            cliStreamRunner = null,
            cliRunner = null,
            onResult = { id, ms -> results[id] = ms },
            onTrace = { traces.add(it) },
        )

        assertEquals(4, results.size)
        assertTrue(traces.any { it.contains("ipc_stream unsupported, falling back to ipc_probe") })
        assertTrue(traces.any { it.contains("coreProbe: end targets=4 delivered=4 ok=1 fail=3") })

        val logs = com.mydrop.vpn.data.LogRepository()
        logs.trace("YumiSub", "fetch failed for https://panel.example.com/sub/secret-token?u=1 status=502")
        logs.trace("YumiProbe", "bad uri vless://secret-uuid@198.51.100.1:443?security=reality#PrivateName")
        val lines = logs.entries.value
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("T/YumiSub:"), "Expected trace tag in App log entry, got: ${lines[0]}")
        assertTrue(lines[0].contains("[redacted-url]"), "Expected URL to be redacted, got: ${lines[0]}")
        assertFalse(lines[0].contains("secret-token"), "URL query/path must never leak into logs")
        assertTrue(lines[1].contains("[redacted-uri]"), "Expected proxy URI to be redacted, got: ${lines[1]}")
        assertFalse(lines[1].contains("secret-uuid") || lines[1].contains("PrivateName"))
    }
}
