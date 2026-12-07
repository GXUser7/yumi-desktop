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

    @Test fun countrySortingModesAndSearchMatchLocalizedNamesAndIsoCodes() {
        val tr1 = sampleNode("🇹🇷 Turkey 1", "198.51.100.1")
        val tr2 = sampleNode("🇹🇷 Turkey 2", "198.51.100.2")
        val tr3 = sampleNode("🇹🇷 Turkey 3", "198.51.100.3")
        val de1 = sampleNode("🇩🇪 Germany 1", "198.51.100.4")
        val de2 = sampleNode("🇩🇪 Germany 2", "198.51.100.5")
        val at1 = sampleNode("🇦🇹 Austria 1", "198.51.100.6")
        val fi1 = sampleNode("🇫🇮 Finland 1", "198.51.100.7")
        val us1 = sampleNode("🇺🇸 USA 1", "198.51.100.8")
        val nodes = listOf(tr1, tr2, tr3, de1, de2, at1, fi1, us1)
        val latencies = mapOf(
            fi1.id to LatencyResult(fi1.id, 24, 1L),
            de2.id to LatencyResult(de2.id, 65, 1L),
            tr1.id to LatencyResult(tr1.id, 130, 1L),
        )

        val ruBuckets = ServerListHelpers.summarizeCountries(nodes, latencies, russian = true, europeLabel = "Европа", otherLabel = "Другие", subscriptionOnly = true)
        assertEquals("TR", ruBuckets.first().code, "summarizeCountries keeps count-descending order for grouped list")

        // ByCount (RU tie-break А–Я): TR (3), DE (2), then AT / US / FI (all 1 -> Австрия, США, Финляндия)
        val ruByCount = ServerListHelpers.sortCountries(ruBuckets, CountryFilterSort.ByCount, russian = true)
        assertEquals(listOf("TR", "DE", "AT", "US", "FI"), ruByCount.map { it.code })

        // Alphabetical RU (А–Я): Австрия (AT), Германия (DE), США (US), Турция (TR), Финляндия (FI)
        val ruSorted = ServerListHelpers.sortCountries(ruBuckets, CountryFilterSort.Alphabetical, russian = true)
        assertEquals(listOf("AT", "DE", "US", "TR", "FI"), ruSorted.map { it.code })
        assertEquals(ruSorted, ServerListHelpers.sortCountriesAlphabetically(ruBuckets, russian = true))

        // Latency: measured ascending (FI 24ms, DE 65ms, TR 130ms), then unmeasured by count & name (AT, US)
        val ruByLatency = ServerListHelpers.sortCountries(ruBuckets, CountryFilterSort.Latency, russian = true)
        assertEquals(listOf("FI", "DE", "TR", "AT", "US"), ruByLatency.map { it.code })

        // English A–Z: Austria (AT), Finland (FI), Germany (DE), Turkey (TR), United States (US)
        val enBuckets = ServerListHelpers.summarizeCountries(nodes, latencies, russian = false, europeLabel = "Europe", otherLabel = "Other", subscriptionOnly = true)
        val enSorted = ServerListHelpers.sortCountries(enBuckets, CountryFilterSort.Alphabetical, russian = false)
        assertEquals(listOf("AT", "FI", "DE", "TR", "US"), enSorted.map { it.code })

        // Search matches Russian name, English name, and ISO code regardless of UI locale
        val deRu = ruSorted.first { it.code == "DE" }
        assertTrue(ServerListHelpers.matchesCountrySearch(deRu, "герм", "Европа", "Другие"))
        assertTrue(ServerListHelpers.matchesCountrySearch(deRu, "Germany", "Европа", "Другие"))
        assertTrue(ServerListHelpers.matchesCountrySearch(deRu, "de", "Европа", "Другие"))
        assertFalse(ServerListHelpers.matchesCountrySearch(deRu, "japan", "Европа", "Другие"))
    }

    @Test fun countryFilterDropdownSupportsSortSwitchSearchAndPinnedSelectionInRuAndEn() {
        val directory = Files.createTempDirectory("yumi-country-filter-ui-").toFile()
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update {
            it.copy(deviceId = "country-ui", subscriptionAutoUpdate = false, subscriptionUpdateOnStart = false, language = AppLanguage.Russian)
        }
        val sub = model.profiles.upsertSubscriptionSource("Quattro VPN", "https://example.com/sub", null, emptyMap())
        // Deliberately make count order (TR > DE > AT/FI), alphabetical order (AT < DE < TR < FI),
        // and latency order (FI 22ms < DE 80ms < TR 140ms < AT unmeasured) all distinct.
        val tr1 = sampleNode("🇹🇷 Стамбул 1", "198.51.100.1", Protocol.VLESS, subId = sub.id)
        val tr2 = sampleNode("🇹🇷 Стамбул 2", "198.51.100.2", Protocol.VLESS, subId = sub.id)
        val tr3 = sampleNode("🇹🇷 Стамбул 3", "198.51.100.3", Protocol.VLESS, subId = sub.id)
        val de1 = sampleNode("🇩🇪 Берлин 1", "198.51.100.4", Protocol.VLESS, subId = sub.id)
        val de2 = sampleNode("🇩🇪 Берлин 2", "198.51.100.5", Protocol.VLESS, subId = sub.id)
        val at1 = sampleNode("🇦🇹 Вена 1", "198.51.100.6", Protocol.VLESS, subId = sub.id)
        val fi1 = sampleNode("🇫🇮 Хельсинки 1", "198.51.100.7", Protocol.VLESS, subId = sub.id)
        model.profiles.applySubscriptionUpdate(sub.id, listOf(tr1, tr2, tr3, de1, de2, at1, fi1), null, "Quattro VPN", null)
        model.profiles.recordLatencies(
            listOf(
                LatencyResult(fi1.id, 22, 1L),
                LatencyResult(de1.id, 80, 1L),
                LatencyResult(tr1.id, 140, 1L),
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

                // Default sort is ByCount: TR (3) -> DE (2) -> AT (1) -> FI (1)
                onNodeWithTag("country-filter-toggle").performClick()
                onNodeWithTag("country-filter-search").assertIsDisplayed()
                onNodeWithTag("country-sort-bar").assertIsDisplayed()
                assertEquals(CountryFilterSort.ByCount, model.settings.value.serverFilterCountrySort)
                val countTrTop = onNodeWithTag("filter-country-TR").fetchSemanticsNode().boundsInRoot.top
                val countDeTop = onNodeWithTag("filter-country-DE").fetchSemanticsNode().boundsInRoot.top
                val countAtTop = onNodeWithTag("filter-country-AT").fetchSemanticsNode().boundsInRoot.top
                val countFiTop = onNodeWithTag("filter-country-FI").fetchSemanticsNode().boundsInRoot.top
                assertTrue(
                    countTrTop < countDeTop && countDeTop < countAtTop && countAtTop < countFiTop,
                    "Default ByCount must sort TR > DE > AT > FI: TR=$countTrTop DE=$countDeTop AT=$countAtTop FI=$countFiTop",
                )

                // Switch to Latency sort inside the dropdown: FI (22ms) -> DE (80ms) -> TR (140ms) -> AT (unmeasured)
                onNodeWithTag("country-sort-latency").performClick()
                assertEquals(CountryFilterSort.Latency, model.settings.value.serverFilterCountrySort)
                val latFiTop = onNodeWithTag("filter-country-FI").fetchSemanticsNode().boundsInRoot.top
                val latDeTop = onNodeWithTag("filter-country-DE").fetchSemanticsNode().boundsInRoot.top
                val latTrTop = onNodeWithTag("filter-country-TR").fetchSemanticsNode().boundsInRoot.top
                val latAtTop = onNodeWithTag("filter-country-AT").fetchSemanticsNode().boundsInRoot.top
                assertTrue(
                    latFiTop < latDeTop && latDeTop < latTrTop && latTrTop < latAtTop,
                    "Latency sort must place FI (22ms) < DE (80ms) < TR (140ms) < AT: FI=$latFiTop DE=$latDeTop TR=$latTrTop AT=$latAtTop",
                )

                // Switch to Alphabetical sort in Russian: Австрия -> Германия -> Турция -> Финляндия (А–Я)
                onNodeWithTag("country-sort-alphabetical").performClick()
                assertEquals(CountryFilterSort.Alphabetical, model.settings.value.serverFilterCountrySort)
                val atTop = onNodeWithTag("filter-country-AT").fetchSemanticsNode().boundsInRoot.top
                val deTop = onNodeWithTag("filter-country-DE").fetchSemanticsNode().boundsInRoot.top
                val trTop = onNodeWithTag("filter-country-TR").fetchSemanticsNode().boundsInRoot.top
                val fiTop = onNodeWithTag("filter-country-FI").fetchSemanticsNode().boundsInRoot.top
                assertTrue(atTop < deTop && deTop < trTop && trTop < fiTop, "Russian country filter must sort А–Я: AT=$atTop DE=$deTop TR=$trTop FI=$fiTop")

                // Search by partial Russian name filters to Germany only, and Exclude mode works on the match
                val searchInput = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("country-filter-search")))
                searchInput.performTextInput("Герм")
                onNodeWithTag("filter-country-DE").assertIsDisplayed()
                onNodeWithTag("filter-country-TR").assertDoesNotExist()
                onNodeWithTag("filter-country-AT").assertDoesNotExist()
                onNodeWithTag("country-mode-exclude").performClick()
                onNodeWithTag("filter-country-DE").performClick()
                assertEquals(setOf("DE"), model.settings.value.serverFilterCountries)
                assertEquals(CountryFilterMode.Exclude, model.settings.value.serverFilterCountryMode)

                // Clearing search pins excluded Germany above Austria under the pinned section header
                onNodeWithTag("country-filter-search-clear").performClick()
                onNodeWithTag("country-filter-selected-section").assertIsDisplayed()
                val pinnedDeTop = onNodeWithTag("filter-country-DE").fetchSemanticsNode().boundsInRoot.top
                val afterPinAtTop = onNodeWithTag("filter-country-AT").fetchSemanticsNode().boundsInRoot.top
                assertTrue(pinnedDeTop < afterPinAtTop, "Selected/excluded country DE must be pinned above AT: DE=$pinnedDeTop AT=$afterPinAtTop")

                // Search by ISO code works; unmatched query shows empty message
                searchInput.performTextInput("fi")
                onNodeWithTag("filter-country-FI").assertIsDisplayed()
                onNodeWithTag("filter-country-DE").assertDoesNotExist()
                onNodeWithTag("country-filter-search-clear").performClick()
                searchInput.performTextInput("zzzzz")
                onNodeWithTag("country-filter-empty").assertIsDisplayed()
                onNodeWithTag("country-filter-search-clear").performClick()

                // Clearing countries keeps the chosen Alphabetical sort persisted
                onNodeWithTag("servers-country-all").performClick()
                assertTrue(model.settings.value.serverFilterCountries.isEmpty())
                assertEquals(CountryFilterSort.Alphabetical, model.settings.value.serverFilterCountrySort)

                // Reopen in English: Alphabetical sort produces Austria -> Finland -> Germany -> Turkey (A–Z)
                runOnIdle { model.settings.update { it.copy(language = AppLanguage.English) } }
                onNodeWithTag("country-filter-toggle").performClick()
                val enAtTop = onNodeWithTag("filter-country-AT").fetchSemanticsNode().boundsInRoot.top
                val enFiTop = onNodeWithTag("filter-country-FI").fetchSemanticsNode().boundsInRoot.top
                val enDeTop = onNodeWithTag("filter-country-DE").fetchSemanticsNode().boundsInRoot.top
                val enTrTop = onNodeWithTag("filter-country-TR").fetchSemanticsNode().boundsInRoot.top
                assertTrue(enAtTop < enFiTop && enFiTop < enDeTop && enDeTop < enTrTop, "English country filter must sort A–Z: AT=$enAtTop FI=$enFiTop DE=$enDeTop TR=$enTrTop")

                // Switching back to ByCount in English restores TR -> DE -> AT -> FI
                onNodeWithTag("country-sort-bycount").performClick()
                assertEquals(CountryFilterSort.ByCount, model.settings.value.serverFilterCountrySort)
                val enCountTrTop = onNodeWithTag("filter-country-TR").fetchSemanticsNode().boundsInRoot.top
                val enCountDeTop = onNodeWithTag("filter-country-DE").fetchSemanticsNode().boundsInRoot.top
                assertTrue(enCountTrTop < enCountDeTop, "English ByCount sort must place TR before DE: TR=$enCountTrTop DE=$enCountDeTop")
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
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

                // Initially Atlanta is both selected and connected: row highlight + check indicator
                // communicate the healthy active state with zero redundant "• Подключён" badge.
                onNodeWithTag("server-card-${atlanta.id}").assertIsSelected()
                onNodeWithTag("server-card-${finland.id}").assertIsNotSelected()
                onNodeWithTag("server-selected-indicator-${atlanta.id}", useUnmergedTree = true).assertIsDisplayed()
                onNodeWithTag("server-connected-badge-${atlanta.id}", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithTag("server-unselected-indicator-${finland.id}", useUnmergedTree = true).assertIsDisplayed()
                assertEquals(1, onAllNodes(selectedIndicators, useUnmergedTree = true).fetchSemanticsNodes().size)

                // User selects Finland while Atlanta remains connected (e.g. pending/rejected hot-swap):
                // ONLY Finland may show the selected checkmark & selected state; Atlanta surfaces its
                // quiet live-tunnel text label with an unchecked radio ring and zero duplicate checkmark.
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
                pillNode.assertTextContains("Показать текущий")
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

    @Test fun calmM3eJumpActionFilterChipsAndExceptionOnlyBadgesWorkInRuAndEn() {
        val directory = Files.createTempDirectory("yumi-servers-calm-m3e-").toFile()
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update {
            it.copy(deviceId = "calm-m3e", subscriptionAutoUpdate = false, subscriptionUpdateOnStart = false, language = AppLanguage.Russian)
        }
        val sub = model.profiles.upsertSubscriptionSource("Quattro VPN", "https://example.com/sub", null, emptyMap())
        val healthy = sampleNode("🇳🇱 Нидерланды #2", "198.51.100.61", Protocol.VLESS, subId = sub.id, groupSize = 6)
        val insecure = sampleNode("🇹🇷 Стамбул TLS", "198.51.100.62", Protocol.HYSTERIA2, subId = sub.id, insecureTls = true)
        model.profiles.applySubscriptionUpdate(sub.id, listOf(healthy, insecure), null, "Quattro VPN", null)
        model.profiles.selectNode(healthy.id)
        model.profiles.recordLatencies(
            listOf(
                LatencyResult(healthy.id, 42, 1L),
                LatencyResult(insecure.id, 0, 1L, failed = true),
            ),
        )
        model.status.value = ServiceStatus(state = "connected", nodeId = healthy.id, connectedAt = 100L, geoReady = true)
        model.activeNode.value = healthy
        model.activeLatency.value = LatencyResult(healthy.id, 42, 1L)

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

                // Explicit jump action label in Russian (never a cryptic server-name-only pill)
                onNodeWithTag("servers-selected-pill").assertIsDisplayed().assertTextContains("Показать текущий")

                // Flat reachable count renders cleanly without slop badge duplication
                onNodeWithTag("servers-reachable-count").assertIsDisplayed().assertTextContains("1 доступно")

                // Healthy selected+connected row omits redundant "Подключён" badge; exception-only
                // "без проверки TLS" badge appears strictly on the insecure node.
                onNodeWithTag("server-connected-badge-${healthy.id}", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithTag("server-insecure-badge-${healthy.id}", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithTag("server-insecure-badge-${insecure.id}", useUnmergedTree = true)
                    .assertIsDisplayed()
                    .assertTextEquals("без проверки TLS")
                onNode(
                    hasText("42 мс") and hasAnyAncestor(hasTestTag("server-latency-${healthy.id}")),
                    useUnmergedTree = true,
                ).assertIsDisplayed()
                onNode(
                    hasText("нет") and hasAnyAncestor(hasTestTag("server-latency-${insecure.id}")),
                    useUnmergedTree = true,
                ).assertIsDisplayed()

                // M3FilterChip selection semantics toggle cleanly, and clicking "Показать текущий"
                // when the selected server is filtered out resets filters to reveal it.
                onNodeWithTag("filter-protocol-HYSTERIA2").assertIsNotSelected().performClick()
                onNodeWithTag("filter-protocol-HYSTERIA2").assertIsSelected()
                onNodeWithTag("server-card-${healthy.id}").assertDoesNotExist()
                onNodeWithTag("servers-selected-pill").performClick()
                onNodeWithTag("server-card-${healthy.id}").assertIsDisplayed()
                onNodeWithTag("filter-protocol-HYSTERIA2").assertIsNotSelected()

                // Country popover SegmentedTrack controls expose clean RadioButton selection semantics.
                onNodeWithTag("country-filter-toggle").performClick()
                onNodeWithTag("country-mode-include").assertIsSelected()
                onNodeWithTag("country-mode-exclude").assertIsNotSelected().performClick()
                onNodeWithTag("country-mode-exclude").assertIsSelected()
                onNodeWithTag("country-sort-bycount").assertIsSelected()
                onNodeWithTag("country-sort-latency").assertIsNotSelected().performClick()
                onNodeWithTag("country-sort-latency").assertIsSelected()
                onNodeWithTag("servers-country-all").performClick()

                // Explicit jump action label localizes cleanly to English ("Show current").
                runOnIdle { model.settings.update { it.copy(language = AppLanguage.English) } }
                onNodeWithTag("servers-selected-pill").assertIsDisplayed().assertTextContains("Show current")
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }
}
