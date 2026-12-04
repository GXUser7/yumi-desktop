package com.yumi.desktop

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.ProfileRepository
import com.mydrop.vpn.data.SettingsRepository
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ServersScreenTest {

    private fun sampleNode(
        name: String,
        host: String,
        protocol: Protocol = Protocol.VLESS,
        subId: String? = "sub-1",
        groupSize: Int = 0,
        insecureTls: Boolean = false,
    ): ProxyNode {
        val settings: ProxySettings = when (protocol) {
            Protocol.HYSTERIA2 -> ProxySettings.Hysteria2(password = "pw-$host")
            Protocol.TROJAN -> ProxySettings.Trojan(password = "pw-$host")
            Protocol.SHADOWSOCKS -> ProxySettings.Shadowsocks(method = "aes-256-gcm", password = "pw-$host")
            else -> ProxySettings.Vless(uuid = "11111111-2222-3333-4444-555555555555", flow = "xtls-rprx-vision")
        }
        val tls = if (protocol == Protocol.SHADOWSOCKS) null else TlsOptions(
            serverName = "sni.example.com",
            insecure = insecureTls,
            fingerprint = if (protocol == Protocol.VLESS) "edge" else "",
            reality = if (protocol == Protocol.VLESS && !insecureTls) RealityOptions("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "0a") else null,
        )
        val group = if (groupSize > 0) {
            NodeGroup(
                members = List(groupSize) { idx ->
                    ProxyNode(
                        id = "",
                        name = "$name member $idx",
                        server = "198.51.101.${idx + 1}",
                        port = 443,
                        settings = settings,
                        tls = tls,
                        subscriptionId = subId,
                    ).identified()
                },
            )
        } else null
        return ProxyNode(
            id = "",
            name = name,
            server = host,
            port = 443,
            settings = settings,
            tls = tls,
            subscriptionId = subId,
            group = group,
        ).identified()
    }

    /* ── Pure ServerListHelpers unit tests ──────────────────────────────────────────────── */

    @Test fun countryDisplayNameHandlesIsoEuropeAndNull() {
        assertEquals("🇩🇪", WorldMap.flagOf("DE"))
        assertEquals("🇳🇱", WorldMap.flagOf("nl"))
        assertNull(WorldMap.flagOf("INVALID"))
        assertEquals("Европа", ServerListHelpers.countryDisplayName("EU", russian = true, europeLabel = "Европа", otherLabel = "Другие"))
        assertEquals("Europe", ServerListHelpers.countryDisplayName("EU", russian = false, europeLabel = "Europe", otherLabel = "Other"))
        assertEquals("Другие", ServerListHelpers.countryDisplayName(null, russian = true, europeLabel = "Европа", otherLabel = "Другие"))
        assertEquals("Germany", ServerListHelpers.countryDisplayName("DE", russian = false, europeLabel = "Europe", otherLabel = "Other"))
    }

    @Test fun parseBadgesSeparatesAutoGroupInsecureFlagAndTechTags() {
        val autoNode = sampleNode("🇳🇱 LTE Авто", "198.51.100.1", Protocol.VLESS, groupSize = 9)
        val parsedAuto = ServerListHelpers.parseBadges(autoNode)
        assertEquals("Auto ×9", parsedAuto.autoBadge)
        assertFalse(parsedAuto.insecureTls)
        assertTrue("REALITY" in parsedAuto.techTags)
        assertTrue("Vision" in parsedAuto.techTags)
        assertTrue("uTLS:edge" in parsedAuto.techTags)

        val insecureNode = sampleNode("🇹🇷 Istanbul", "198.51.100.2", Protocol.TROJAN, insecureTls = true)
        val parsedInsecure = ServerListHelpers.parseBadges(insecureNode)
        assertNull(parsedInsecure.autoBadge)
        assertTrue(parsedInsecure.insecureTls)
    }

    @Test fun sortAndFastestAndGroupedEntriesHandleAllModesCleanly() {
        val de1 = sampleNode("🇩🇪 Frankfurt 1", "198.51.100.1", Protocol.VLESS)
        val de2 = sampleNode("🇩🇪 Frankfurt 2", "198.51.100.2", Protocol.VLESS)
        val fi = sampleNode("🇫🇮 Helsinki", "198.51.100.3", Protocol.HYSTERIA2)
        val jpDead = sampleNode("🇯🇵 Tokyo", "198.51.100.4", Protocol.SHADOWSOCKS)
        val noFlag = sampleNode("Alpha Relay", "198.51.100.5", Protocol.TROJAN)
        val all = listOf(de1, de2, fi, jpDead, noFlag)
        val latencies = mapOf(
            de1.id to LatencyResult(de1.id, 120, 1L),
            de2.id to LatencyResult(de2.id, 60, 1L),
            fi.id to LatencyResult(fi.id, 28, 1L),
            jpDead.id to LatencyResult(jpDead.id, 0, 1L, failed = true),
        )

        // Latency sort: alive ascending -> unmeasured -> failed
        assertEquals(listOf(fi, de2, de1, noFlag, jpDead), ServerListHelpers.sortNodes(all, ServerSort.Latency, latencies))
        // Name sort strips leading emoji flags
        assertEquals(listOf(noFlag, de1, de2, fi, jpDead), ServerListHelpers.sortNodes(all, ServerSort.Name, latencies))
        // Fastest ignores failed & unmeasured
        assertEquals(fi, ServerListHelpers.findFastest(all, latencies))
        assertNull(ServerListHelpers.findFastest(listOf(jpDead, noFlag), latencies))

        // Grouped entries collapse & expand country buckets cleanly
        val expanded = ServerListHelpers.buildGroupedEntries(all, latencies, emptySet(), russian = false, europeLabel = "Europe", otherLabel = "Other")
        val deHeader = expanded.first() as ServerListEntry.CountryHeader
        assertEquals("DE", deHeader.bucket.code)
        assertEquals(2, deHeader.bucket.count)
        assertEquals(60, deHeader.bucket.bestLatencyMs)

        val collapsedDe = ServerListHelpers.buildGroupedEntries(all, latencies, setOf("DE"), russian = false, europeLabel = "Europe", otherLabel = "Other")
        assertTrue((collapsedDe.first() as ServerListEntry.CountryHeader).collapsed)
        assertEquals(expanded.size - 2, collapsedDe.size)
    }

    /* ── DesktopModel single-node ping, cancelPing & concurrency safety ─────────────────── */

    @Test fun singleNodePingAndCancelBatchPingWorkIndependently() = runTest {
        val directory = Files.createTempDirectory("yumi-servers-ping-").toFile()
        val backend = object : TunnelBackend {
            override suspend fun request(request: ServiceRequest) = ServiceStatus(state = "disconnected", geoReady = true)
        }
        val probed = mutableListOf<String>()
        SettingsRepository(directory, backgroundScope).update { it.copy(deviceId = "test", subscriptionAutoUpdate = false) }
        val n1 = sampleNode("🇩🇪 One", "198.51.100.1", Protocol.VLESS)
        val n2 = sampleNode("🇫🇮 Two", "198.51.100.2", Protocol.HYSTERIA2)
        ProfileRepository(directory, backgroundScope).addNodes(listOf(n1, n2))

        val model = DesktopModel(backend, directory, backgroundScope, measureLatency = { node, _ ->
            probed += node.id
            delay(500)
            LatencyResult(node.id, if (node.id == n1.id) 33 else 77, testScheduler.currentTime)
        })
        try {
            runCurrent()
            model.pingNode(n2.id)
            runCurrent()
            assertTrue(n2.id in model.pingingNodeIds.value)
            advanceTimeBy(501); runCurrent()
            assertFalse(n2.id in model.pingingNodeIds.value)
            assertEquals(listOf(n2.id), probed)
            assertEquals(77, model.profiles.state.value.latencies[n2.id]?.millis)
            assertNull(model.profiles.state.value.latencies[n1.id])

            model.ping(); runCurrent()
            assertTrue(model.pinging.value)
            model.cancelPing(); runCurrent()
            assertFalse(model.pinging.value)
            assertNull(model.pingProgress.value)
            advanceTimeBy(1000); runCurrent()
            assertNull(model.profiles.state.value.latencies[n1.id], "Cancelled sweep must not record unfinished results")
        } finally {
            model.close()
            directory.deleteRecursively()
        }
    }

    @Test fun concurrentAndImmediateSingleNodePingLeavesNoStuckState() = runTest {
        val directory = Files.createTempDirectory("yumi-servers-single-race-").toFile()
        val backend = object : TunnelBackend {
            override suspend fun request(request: ServiceRequest) = ServiceStatus(state = "disconnected", geoReady = true)
        }
        val n1 = sampleNode("🇩🇪 Fast", "198.51.100.31", Protocol.VLESS, subId = null)
        val n2 = sampleNode("🇫🇮 Slow", "198.51.100.32", Protocol.HYSTERIA2, subId = null)
        SettingsRepository(directory, backgroundScope).update { it.copy(deviceId = "race", subscriptionAutoUpdate = false) }
        ProfileRepository(directory, backgroundScope).addNodes(listOf(n1, n2))

        var slowCalls = 0
        val gate = CompletableDeferred<Unit>()
        val model = DesktopModel(backend, directory, backgroundScope, measureLatency = { node, _ ->
            if (node.id == n1.id) {
                LatencyResult(node.id, 19, testScheduler.currentTime)
            } else {
                slowCalls++
                gate.await()
                LatencyResult(node.id, 64, testScheduler.currentTime)
            }
        })
        try {
            runCurrent()
            model.pingNode(n1.id)
            runCurrent()
            assertFalse(n1.id in model.pingingNodeIds.value)
            assertEquals(19, model.profiles.state.value.latencies[n1.id]?.millis)

            model.profiles.clearLatencies()
            model.pingNode(n1.id)
            runCurrent()
            assertEquals(19, model.profiles.state.value.latencies[n1.id]?.millis)

            model.pingNode(n2.id)
            model.pingNode(n2.id)
            runCurrent()
            assertEquals(1, slowCalls)
            assertTrue(n2.id in model.pingingNodeIds.value)
            gate.complete(Unit)
            runCurrent()
            assertFalse(n2.id in model.pingingNodeIds.value)
            assertEquals(64, model.profiles.state.value.latencies[n2.id]?.millis)
        } finally {
            model.close()
            directory.deleteRecursively()
        }
    }

    /* ── Compose UI tests (v1.1.0 persisted filters, manual delete, grouping, fastest) ──── */

    @Test fun persistedFiltersIncludeExcludeCountriesSortGroupingAndManualDeleteWorkInUi() {
        val directory = Files.createTempDirectory("yumi-servers-ui-").toFile()
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update { it.copy(deviceId = "ui-test", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        val sub = model.profiles.upsertSubscriptionSource("Quattro VPN", "https://example.com/sub", null, emptyMap())
        val deAuto = sampleNode("🇩🇪 Авто Германия", "198.51.100.1", Protocol.VLESS, subId = sub.id, groupSize = 8)
        val fiHy2 = sampleNode("🇫🇮 Финляндия", "198.51.100.2", Protocol.HYSTERIA2, subId = sub.id)
        val trTrojan = sampleNode("🇹🇷 Турция", "198.51.100.3", Protocol.TROJAN, subId = sub.id)
        val manualNode = sampleNode("🇳🇱 Manual Relay", "198.51.100.9", Protocol.VLESS, subId = null)
        model.profiles.applySubscriptionUpdate(sub.id, listOf(deAuto, fiHy2, trTrojan), null, "Quattro VPN", null)
        model.profiles.addNodes(listOf(manualNode))
        model.profiles.selectNode(trTrojan.id)
        model.profiles.recordLatencies(
            listOf(
                LatencyResult(deAuto.id, 95, 1L),
                LatencyResult(fiHy2.id, 28, 1L),
                LatencyResult(trTrojan.id, 210, 1L),
                LatencyResult(manualNode.id, 150, 1L),
            ),
        )

        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(1080.dp, 720.dp)) {
                            YumiApp(model, Page.Servers)
                        }
                    }
                }

                val cards = SemanticsMatcher("server cards") {
                    it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("server-card-") == true
                }
                assertEquals(4, onAllNodes(cards).fetchSemanticsNodes().size)

                // Manual server has delete button; subscription server does not
                onNodeWithTag("server-delete-${manualNode.id}").assertIsDisplayed()
                onNodeWithTag("server-delete-${deAuto.id}").assertDoesNotExist()

                // Deleting manual server removes it cleanly
                onNodeWithTag("server-delete-${manualNode.id}").performClick()
                waitUntil { model.profiles.nodes.none { it.id == manualNode.id } }
                assertEquals(3, onAllNodes(cards).fetchSemanticsNodes().size)

                // Fastest selects Finland (28 ms)
                onNodeWithTag("fastest-server").performClick()
                waitUntil { model.profiles.state.value.selectedNodeId == fiHy2.id }

                // Auto filter shows only deAuto
                onNodeWithTag("servers-filter-auto").performClick()
                assertEquals(1, onAllNodes(cards).fetchSemanticsNodes().size)
                onNodeWithTag("server-card-${deAuto.id}").assertIsDisplayed()

                // Clear resets all filters
                onNodeWithTag("clear-server-filters").performClick()
                assertEquals(3, onAllNodes(cards).fetchSemanticsNodes().size)

                // Persisted multi-select protocol filter (v1.1.0 ServerFilter)
                onNodeWithTag("filter-protocol-HYSTERIA2").performClick()
                assertEquals(1, onAllNodes(cards).fetchSemanticsNodes().size)
                onNodeWithTag("filter-protocol-TROJAN").performClick()
                assertEquals(2, onAllNodes(cards).fetchSemanticsNodes().size)
                onNodeWithTag("clear-server-filters").performClick()
                assertEquals(3, onAllNodes(cards).fetchSemanticsNodes().size)

                // Persisted Exclude country filter (v1.1.0 CountryFilterMode.Exclude)
                onNodeWithTag("country-filter-toggle").performClick()
                onNodeWithTag("country-mode-exclude").performClick()
                onNodeWithTag("filter-country-DE").performClick()
                assertEquals(2, onAllNodes(cards).fetchSemanticsNodes().size)
                onNodeWithTag("server-card-${deAuto.id}").assertDoesNotExist()
                onNodeWithTag("servers-country-all").performClick()
                assertEquals(3, onAllNodes(cards).fetchSemanticsNodes().size)

                // Persisted Sort by latency moves 28 ms Finland above 95 ms Germany
                onNodeWithTag("sort-servers").performClick()
                onNodeWithTag("servers-sort-latency").performClick()
                val fiTop = onNodeWithTag("server-card-${fiHy2.id}").fetchSemanticsNode().boundsInRoot.top
                val deTop = onNodeWithTag("server-card-${deAuto.id}").fetchSemanticsNode().boundsInRoot.top
                assertTrue(fiTop < deTop, "Latency sort must place 28 ms server above 95 ms server")

                // Group by country displays collapsible headers
                onNodeWithTag("country-filter-toggle").performClick()
                onNodeWithTag("servers-group-country-toggle").performClick()
                onNodeWithTag("country-header-DE").assertIsDisplayed().performClick()
                onNodeWithTag("server-card-${deAuto.id}").assertDoesNotExist()
                onNodeWithTag("country-header-DE").performClick()
                onNodeWithTag("server-card-${deAuto.id}").assertIsDisplayed()
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun fastestWithUnmeasuredServersPingsSelectsLowestLatencyAndUncollapsesCountry() {
        val directory = Files.createTempDirectory("yumi-servers-fastest-unmeasured-").toFile()
        val deSlow = sampleNode("🇩🇪 Германия", "198.51.100.21", Protocol.VLESS, subId = null)
        val fiFast = sampleNode("🇫🇮 Финляндия", "198.51.100.22", Protocol.HYSTERIA2, subId = null)
        val backend = object : TunnelBackend {
            override suspend fun request(request: ServiceRequest) = ServiceStatus(state = "disconnected", geoReady = true)
        }
        val model = DesktopModel(
            backend = backend,
            directory = directory,
            measureLatency = { node, _ ->
                delay(40)
                LatencyResult(node.id, if (node.id == fiFast.id) 25 else 180, System.currentTimeMillis())
            },
        )
        model.settings.update { it.copy(deviceId = "fastest-test", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        model.profiles.addNodes(listOf(deSlow, fiFast))
        model.profiles.selectNode(deSlow.id)
        model.setServerGroupByCountry(true)
        assertTrue(model.profiles.state.value.latencies.isEmpty())

        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(1080.dp, 720.dp)) {
                            YumiApp(model, Page.Servers)
                        }
                    }
                }

                onNodeWithTag("country-header-FI").assertIsDisplayed().performClick()
                onNodeWithTag("server-card-${fiFast.id}").assertDoesNotExist()

                onNodeWithTag("fastest-server").performClick()
                waitUntil(timeoutMillis = 5_000) {
                    model.profiles.state.value.selectedNodeId == fiFast.id && !model.pinging.value
                }
                onNodeWithTag("server-card-${fiFast.id}").assertIsDisplayed()
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun missingActiveServerBannerEmptyStateAndStaleCountryResolutionWorkCleanly() {
        val directory = Files.createTempDirectory("yumi-servers-states-").toFile()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val model = DesktopModel(DemoBackend(), directory, scope)
        model.settings.update { it.copy(deviceId = "states", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(860.dp, 720.dp)) {
                            YumiApp(model, Page.Servers)
                        }
                    }
                }

                // Empty subscription state shows CTA button
                onNodeWithTag("servers-empty-subscriptions").assertIsDisplayed()

                // Add subscription servers, filter to FI, then remove FI in refresh -> ServerFilter resolves stale country cleanly
                val sub = model.profiles.upsertSubscriptionSource("Quattro", "https://example.com/sub", null, emptyMap())
                val de = sampleNode("🇩🇪 Berlin", "198.51.100.9", Protocol.VLESS, subId = sub.id)
                val fi = sampleNode("🇫🇮 Helsinki", "198.51.100.10", Protocol.HYSTERIA2, subId = sub.id)
                runOnIdle {
                    model.profiles.applySubscriptionUpdate(sub.id, listOf(de, fi), null, "Quattro", null)
                    model.toggleCountryFilter("FI")
                }
                onNodeWithTag("server-card-${fi.id}").assertIsDisplayed()
                onNodeWithTag("server-card-${de.id}").assertDoesNotExist()

                runOnIdle {
                    model.profiles.applySubscriptionUpdate(sub.id, listOf(de), null, "Quattro", null)
                    model.status.value = ServiceStatus(state = "connected", nodeId = "removed-node-id", connectedAt = 1L)
                    model.activeNode.value = null
                }
                onNodeWithTag("server-card-${de.id}").assertIsDisplayed()
                onNodeWithTag("servers-missing-active-banner").assertIsDisplayed()

                // Verify search & ping remain perfectly aligned at narrow 860dp width
                val search = onNodeWithTag("server-search").fetchSemanticsNode().boundsInRoot
                val ping = onNodeWithTag("ping-servers").fetchSemanticsNode().boundsInRoot
                assertEquals(search.height, ping.height, 0.5f)
                assertEquals(search.top, ping.top, 0.5f)
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun selectedMismatchWithConnectedShowsOnlyOneSelectedCardAndUnambiguousStates() {
        val directory = Files.createTempDirectory("yumi-servers-single-select-").toFile()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val model = DesktopModel(DemoBackend(), directory, scope)
        model.settings.update { it.copy(deviceId = "single-select", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        val sub = model.profiles.upsertSubscriptionSource("Quattro VPN", "https://example.com/sub", null, emptyMap())
        val atlanta = sampleNode("🇺🇸 ⚡ ⭐ США, Атланта | Hysteria2", "198.51.100.41", Protocol.HYSTERIA2, subId = sub.id)
        val denver = sampleNode("🇺🇸 ⚡ ⭐ США, Денвер", "198.51.100.42", Protocol.VLESS, subId = sub.id)
        val finland = sampleNode("🇫🇮 🎮 ⚡ ⭐ Финляндия", "198.51.100.43", Protocol.VLESS, subId = sub.id)
        model.profiles.applySubscriptionUpdate(sub.id, listOf(atlanta, denver, finland), null, "Quattro VPN", null)
        model.profiles.selectNode(atlanta.id)
        model.status.value = ServiceStatus(state = "connected", nodeId = atlanta.id, connectedAt = 100L, geoReady = true)
        model.activeNode.value = atlanta
        model.connectionHealth.value = ConnectionHealth.Reachable

        val selectedIndicators = SemanticsMatcher("selected server indicator") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("server-selected-indicator-") == true
        }
        val switchingIndicators = SemanticsMatcher("switching server indicator") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("server-switching-indicator-") == true
        }

        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(1080.dp, 720.dp)) {
                            YumiApp(model, Page.Servers)
                        }
                    }
                }

                // Initially Atlanta is both selected and connected.
                onNodeWithTag("server-card-${atlanta.id}").assertIsSelected()
                onNodeWithTag("server-card-${finland.id}").assertIsNotSelected()
                onNodeWithTag("server-selected-indicator-${atlanta.id}", useUnmergedTree = true).assertIsDisplayed()
                onNodeWithTag("server-connected-badge-${atlanta.id}", useUnmergedTree = true).assertIsDisplayed()
                onNodeWithTag("server-unselected-indicator-${finland.id}", useUnmergedTree = true).assertIsDisplayed()
                assertEquals(1, onAllNodes(selectedIndicators, useUnmergedTree = true).fetchSemanticsNodes().size)

                // User selects Finland while Atlanta remains connected (e.g. pending/rejected hot-swap):
                // ONLY Finland may show the selected checkmark & selected state; Atlanta keeps its
                // connected pill with an unchecked radio ring and zero duplicate checkmark.
                runOnIdle {
                    model.profiles.selectNode(finland.id)
                }
                onNodeWithTag("server-card-${finland.id}").assertIsSelected()
                onNodeWithTag("server-card-${atlanta.id}").assertIsNotSelected()
                onNodeWithTag("server-card-${denver.id}").assertIsNotSelected()
                onNodeWithTag("server-selected-indicator-${finland.id}", useUnmergedTree = true).assertIsDisplayed()
                onNodeWithTag("server-selected-indicator-${atlanta.id}", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithTag("server-unselected-indicator-${atlanta.id}", useUnmergedTree = true).assertIsDisplayed()
                onNodeWithTag("server-connected-badge-${atlanta.id}", useUnmergedTree = true).assertIsDisplayed()
                assertEquals(
                    1,
                    onAllNodes(selectedIndicators, useUnmergedTree = true).fetchSemanticsNodes().size,
                    "Exactly one server card may display the active selected indicator when selectedId != connectedId",
                )

                // While hot-swap to Finland is actively in flight: Finland shows switching spinner + badge,
                // Atlanta stays unselected with unchecked ring + connected pill.
                runOnIdle {
                    model.switching.value = true
                }
                onNodeWithTag("server-card-${finland.id}").assertIsSelected()
                onNodeWithTag("server-switching-indicator-${finland.id}", useUnmergedTree = true).assertIsDisplayed()
                onNodeWithTag("server-switching-badge-${finland.id}", useUnmergedTree = true).assertIsDisplayed()
                onNodeWithTag("server-unselected-indicator-${atlanta.id}", useUnmergedTree = true).assertIsDisplayed()
                onNodeWithTag("server-selected-indicator-${atlanta.id}", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithTag("server-connected-badge-${atlanta.id}", useUnmergedTree = true).assertIsDisplayed()
                assertEquals(0, onAllNodes(selectedIndicators, useUnmergedTree = true).fetchSemanticsNodes().size)
                assertEquals(1, onAllNodes(switchingIndicators, useUnmergedTree = true).fetchSemanticsNodes().size)
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Test fun tooltipPlacementAndSelectedServerTooltipNeverOverlapAnchor() {
        val anchorBounds = IntRect(left = 400, top = 120, right = 620, bottom = 156)
        val windowSize = IntSize(1080, 720)
        val popupSize = IntSize(220, 32)
        val providers = linkedMapOf<TooltipPosition, PopupPositionProvider>()

        runComposeUiTest {
            setContent {
                for (pos in TooltipPosition.entries) {
                    providers[pos] = tooltipPlacementFor(pos, gap = 8.dp).positionProvider(Offset.Zero)
                }
            }
            runOnIdle {
                for ((pos, provider) in providers) {
                    val topLeft = provider.calculatePosition(anchorBounds, windowSize, LayoutDirection.Ltr, popupSize)
                    val popupRect = IntRect(
                        left = topLeft.x,
                        top = topLeft.y,
                        right = topLeft.x + popupSize.width,
                        bottom = topLeft.y + popupSize.height,
                    )
                    val overlaps = popupRect.left < anchorBounds.right &&
                        popupRect.right > anchorBounds.left &&
                        popupRect.top < anchorBounds.bottom &&
                        popupRect.bottom > anchorBounds.top
                    assertFalse(overlaps, "Tooltip placement $pos overlapped anchor: popup=$popupRect anchor=$anchorBounds")
                    when (pos) {
                        TooltipPosition.AboveCenter,
                        TooltipPosition.AboveStartAligned,
                        TooltipPosition.AboveEndAligned,
                        -> assertTrue(popupRect.bottom <= anchorBounds.top - 8, "$pos must sit strictly above anchor")
                        TooltipPosition.BelowCenter,
                        TooltipPosition.BelowStartAligned,
                        TooltipPosition.BelowEndAligned,
                        -> assertTrue(popupRect.top >= anchorBounds.bottom + 8, "$pos must sit strictly below anchor")
                        TooltipPosition.LeftCenter ->
                            assertTrue(popupRect.right <= anchorBounds.left - 8, "$pos must sit strictly left of anchor")
                        TooltipPosition.RightCenter ->
                            assertTrue(popupRect.left >= anchorBounds.right + 8, "$pos must sit strictly right of anchor")
                    }
                    when (pos) {
                        TooltipPosition.AboveEndAligned, TooltipPosition.BelowEndAligned ->
                            assertEquals(anchorBounds.right, popupRect.right, "$pos must align flush with anchor right")
                        TooltipPosition.AboveStartAligned, TooltipPosition.BelowStartAligned ->
                            assertEquals(anchorBounds.left, popupRect.left, "$pos must align flush with anchor left")
                        else -> Unit
                    }
                }
            }
        }

        // End-to-end hover test on SelectedServerJumpPill: verify delay & non-overlapping rendered bounds.
        val directory = Files.createTempDirectory("yumi-servers-tooltip-hover-").toFile()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val model = DesktopModel(DemoBackend(), directory, scope)
        model.settings.update { it.copy(deviceId = "tooltip-hover", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        val node = sampleNode("🇺🇸 США, Атланта | Hysteria2", "198.51.100.51", Protocol.HYSTERIA2, subId = null)
        model.profiles.addNodes(listOf(node))
        model.profiles.selectNode(node.id)
        model.status.value = ServiceStatus(state = "connected", nodeId = node.id, connectedAt = 100L, geoReady = true)
        model.activeNode.value = node
        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(1080.dp, 720.dp)) {
                            YumiApp(model, Page.Servers)
                        }
                    }
                }
                val pillNode = onNodeWithTag("servers-selected-pill").assertIsDisplayed()
                val pillBounds = pillNode.fetchSemanticsNode().boundsInRoot
                val fastestBounds = onNodeWithTag("fastest-server").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val pingBounds = onNodeWithTag("ping-servers").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                pillNode.performMouseInput { moveTo(center) }
                // Brief hover must not flash tooltip before delayMillis (500ms).
                mainClock.advanceTimeBy(200)
                onNodeWithTag("servers-selected-tooltip").assertDoesNotExist()
                // After hover delay, tooltip opens cleanly to the LEFT of the pill with zero overlap
                // against the pill, Fastest button, or Ping button.
                mainClock.advanceTimeBy(450)
                waitUntil(timeoutMillis = 2_000) {
                    onAllNodesWithTag("servers-selected-tooltip").fetchSemanticsNodes().isNotEmpty()
                }
                val tooltipBounds = onNodeWithTag("servers-selected-tooltip").assertIsDisplayed()
                    .fetchSemanticsNode().boundsInRoot
                assertTrue(
                    tooltipBounds.right <= pillBounds.left - 4f,
                    "Selected-server tooltip must sit strictly left of the pill (tooltip=$tooltipBounds, pill=$pillBounds)",
                )
                for ((name, rect) in listOf(
                    "servers-selected-pill" to pillBounds,
                    "fastest-server" to fastestBounds,
                    "ping-servers" to pingBounds,
                )) {
                    val intersects = tooltipBounds.left < rect.right &&
                        tooltipBounds.right > rect.left &&
                        tooltipBounds.top < rect.bottom &&
                        tooltipBounds.bottom > rect.top
                    assertFalse(
                        intersects,
                        "Selected-server tooltip must not overlap $name (tooltip=$tooltipBounds, $name=$rect)",
                    )
                }
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }
}
