package com.yumi.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CountryFilterMode
import com.mydrop.vpn.core.model.CountryFilterSort
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.Protocol
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ServerFilter
import com.mydrop.vpn.core.model.ServerSort
import com.mydrop.vpn.core.model.WorldMap
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.ui.components.rememberEmojiText
import com.mydrop.vpn.ui.theme.LocalSemanticColors
import com.mydrop.vpn.ui.theme.MonoStyle
import com.mydrop.vpn.ui.theme.MyDropSemanticColors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.text.Collator
import java.util.Locale

/* ── Pure helpers built directly on v1.1.0 ServerFilter / WorldMap ────────────────────────── */

internal const val MANUAL_SOURCE_FILTER = "__manual__"
internal const val OTHER_COUNTRY_FILTER = "__other__"

internal data class CountryBucket(
    val code: String?,
    val filterKey: String,
    val flag: String,
    val displayName: String,
    val count: Int,
    val bestLatencyMs: Int?,
)

internal data class SourceBucket(
    val filterKey: String,
    val title: String,
    val count: Int,
)

internal data class ParsedServerBadges(
    val autoBadge: String?,
    val insecureTls: Boolean,
    val techTags: List<String>,
)

internal sealed interface ServerListEntry {
    val key: String
    val contentType: String

    data class CountryHeader(
        val bucket: CountryBucket,
        val collapsed: Boolean,
    ) : ServerListEntry {
        override val key: String get() = "country-${bucket.filterKey}"
        override val contentType: String get() = "country-header"
    }

    data class NodeRow(val node: ProxyNode) : ServerListEntry {
        override val key: String get() = node.id
        override val contentType: String get() = "server"
    }
}

internal object ServerListHelpers {

    /** Localized human-readable country label for a flag ISO code, offline via JVM Locale data. */
    fun countryDisplayName(code: String?, russian: Boolean, europeLabel: String, otherLabel: String): String {
        if (code.isNullOrBlank()) return otherLabel
        val upper = code.uppercase(Locale.ROOT)
        if (upper == "EU") return europeLabel
        val locale = if (russian) Locale.forLanguageTag("ru") else Locale.ENGLISH
        val resolved = Locale.Builder().setRegion(upper).build().getDisplayCountry(locale)
        return if (resolved.isBlank() || resolved.equals(upper, ignoreCase = true)) upper else resolved
    }

    /** Sorts country buckets according to the chosen filter sort mode, keeping Other last. */
    fun sortCountries(
        buckets: List<CountryBucket>,
        sort: CountryFilterSort,
        russian: Boolean,
    ): List<CountryBucket> {
        val locale = if (russian) Locale.forLanguageTag("ru") else Locale.ENGLISH
        val collator = Collator.getInstance(locale)
        return when (sort) {
            CountryFilterSort.Alphabetical -> sortCountriesAlphabetically(buckets, russian)
            CountryFilterSort.ByCount -> buckets.sortedWith { a, b ->
                val nullOrder = (a.code == null).compareTo(b.code == null)
                if (nullOrder != 0) return@sortedWith nullOrder
                val countOrder = b.count.compareTo(a.count)
                if (countOrder != 0) return@sortedWith countOrder
                val nameOrder = collator.compare(a.displayName, b.displayName)
                if (nameOrder != 0) return@sortedWith nameOrder
                (a.code.orEmpty()).compareTo(b.code.orEmpty(), ignoreCase = true)
            }
            CountryFilterSort.Latency -> buckets.sortedWith { a, b ->
                val nullOrder = (a.code == null).compareTo(b.code == null)
                if (nullOrder != 0) return@sortedWith nullOrder
                val aMs = a.bestLatencyMs ?: Int.MAX_VALUE
                val bMs = b.bestLatencyMs ?: Int.MAX_VALUE
                val latencyOrder = aMs.compareTo(bMs)
                if (latencyOrder != 0) return@sortedWith latencyOrder
                val countOrder = b.count.compareTo(a.count)
                if (countOrder != 0) return@sortedWith countOrder
                val nameOrder = collator.compare(a.displayName, b.displayName)
                if (nameOrder != 0) return@sortedWith nameOrder
                (a.code.orEmpty()).compareTo(b.code.orEmpty(), ignoreCase = true)
            }
        }
    }

    /** Sorts country buckets alphabetically in the active locale (А–Я in Russian, A–Z in English), keeping Other last. */
    fun sortCountriesAlphabetically(buckets: List<CountryBucket>, russian: Boolean): List<CountryBucket> {
        val locale = if (russian) Locale.forLanguageTag("ru") else Locale.ENGLISH
        val collator = Collator.getInstance(locale)
        return buckets.sortedWith { a, b ->
            val nullOrder = (a.code == null).compareTo(b.code == null)
            if (nullOrder != 0) return@sortedWith nullOrder
            val nameOrder = collator.compare(a.displayName, b.displayName)
            if (nameOrder != 0) return@sortedWith nameOrder
            (a.code.orEmpty()).compareTo(b.code.orEmpty(), ignoreCase = true)
        }
    }

    /** Matches a country bucket against an ISO code, active localized name, Russian name, or English name. */
    fun matchesCountrySearch(
        bucket: CountryBucket,
        query: String,
        europeLabel: String,
        otherLabel: String,
    ): Boolean {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return true
        val code = bucket.code
        if (code != null && code.contains(trimmed, ignoreCase = true)) return true
        if (bucket.displayName.contains(trimmed, ignoreCase = true)) return true
        if (code == null) return false
        val ruName = countryDisplayName(code, russian = true, europeLabel = europeLabel, otherLabel = otherLabel)
        if (ruName.contains(trimmed, ignoreCase = true)) return true
        val enName = countryDisplayName(code, russian = false, europeLabel = europeLabel, otherLabel = otherLabel)
        return enName.contains(trimmed, ignoreCase = true)
    }

    /** Strips leading emoji / punctuation so alphabetical Name sorting compares actual text cleanly. */
    fun sortNameKey(name: String): String {
        val index = name.indexOfFirst { it.isLetterOrDigit() }
        return (if (index >= 0) name.substring(index) else name).trim().lowercase(Locale.ROOT)
    }

    /** Splits [ProxyNode.badges] into structured slots so the row renders crisp pills instead of one flat string. */
    fun parseBadges(node: ProxyNode): ParsedServerBadges {
        var autoBadge: String? = null
        var insecureTls = false
        val tech = mutableListOf<String>()
        for (badge in node.badges) {
            when {
                badge.startsWith("Auto ×") -> autoBadge = badge
                badge == "no-verify" -> insecureTls = true
                else -> tech += badge
            }
        }
        return ParsedServerBadges(autoBadge = autoBadge, insecureTls = insecureTls, techTags = tech)
    }

    /** Sorts nodes with Default order zero-cost and Latency placing live nodes ahead of unmeasured/failed. */
    fun sortNodes(
        nodes: List<ProxyNode>,
        sort: ServerSort,
        latencies: Map<String, LatencyResult>,
    ): List<ProxyNode> = when (sort) {
        ServerSort.Default -> nodes
        ServerSort.Latency -> nodes.sortedWith(
            compareBy<ProxyNode>(
                { latencyRank(latencies[it.id]) },
                { latencies[it.id]?.takeIf { r -> !r.failed && r.millis > 0 }?.millis ?: Int.MAX_VALUE },
                { sortNameKey(it.name) },
            ),
        )
        ServerSort.Name -> nodes.sortedBy { sortNameKey(it.name) }
        ServerSort.Protocol -> nodes.sortedWith(
            compareBy<ProxyNode>(
                { it.protocol.label },
                { latencyRank(latencies[it.id]) },
                { latencies[it.id]?.takeIf { r -> !r.failed && r.millis > 0 }?.millis ?: Int.MAX_VALUE },
                { sortNameKey(it.name) },
            ),
        )
    }

    private fun latencyRank(result: LatencyResult?): Int = when {
        result != null && !result.failed && result.millis > 0 -> 0
        result == null -> 1
        else -> 2
    }

    /** Returns the alive node with the lowest measured latency, or null if none are alive/measured. */
    fun findFastest(nodes: List<ProxyNode>, latencies: Map<String, LatencyResult>): ProxyNode? =
        nodes.asSequence()
            .mapNotNull { node ->
                val result = latencies[node.id]
                if (result != null && !result.failed && result.millis > 0) node to result.millis else null
            }
            .minByOrNull { it.second }
            ?.first

    /** Aggregates country buckets (sorted by count descending, Other last) with best measured latency. */
    fun summarizeCountries(
        nodes: List<ProxyNode>,
        latencies: Map<String, LatencyResult>,
        russian: Boolean,
        europeLabel: String,
        otherLabel: String,
        subscriptionOnly: Boolean = false,
    ): List<CountryBucket> {
        val grouped = LinkedHashMap<String?, MutableList<ProxyNode>>()
        for (node in nodes) {
            if (subscriptionOnly && node.subscriptionId == null) continue
            val code = WorldMap.countryCodeOf(node.name)
            if (subscriptionOnly && code == null) continue
            grouped.getOrPut(code) { mutableListOf() }.add(node)
        }
        return grouped.entries.map { (code, list) ->
            val best = list.asSequence()
                .mapNotNull { latencies[it.id]?.takeIf { r -> !r.failed && r.millis > 0 }?.millis }
                .minOrNull()
            CountryBucket(
                code = code,
                filterKey = code ?: OTHER_COUNTRY_FILTER,
                flag = code?.let(WorldMap::flagOf).orEmpty(),
                displayName = countryDisplayName(code, russian, europeLabel, otherLabel),
                count = list.size,
                bestLatencyMs = best,
            )
        }.sortedWith(
            compareBy<CountryBucket>(
                { it.code == null },
                { -it.count },
                { it.displayName.lowercase(Locale.ROOT) },
            ),
        )
    }

    /** Builds collapsible country sections for grouped list mode. */
    fun buildGroupedEntries(
        nodes: List<ProxyNode>,
        latencies: Map<String, LatencyResult>,
        collapsedKeys: Set<String>,
        russian: Boolean,
        europeLabel: String,
        otherLabel: String,
    ): List<ServerListEntry> {
        val byCountry = LinkedHashMap<String?, MutableList<ProxyNode>>()
        for (node in nodes) {
            val code = WorldMap.countryCodeOf(node.name)
            byCountry.getOrPut(code) { mutableListOf() }.add(node)
        }
        val buckets = summarizeCountries(nodes, latencies, russian, europeLabel, otherLabel, subscriptionOnly = false)
        return buildList {
            for (bucket in buckets) {
                val collapsed = bucket.filterKey in collapsedKeys
                add(ServerListEntry.CountryHeader(bucket, collapsed))
                if (!collapsed) {
                    byCountry[bucket.code].orEmpty().forEach { add(ServerListEntry.NodeRow(it)) }
                }
            }
        }
    }
}

/* ── Main Servers Screen ──────────────────────────────────────────────────────────────────── */

@Composable
internal fun ServersPage(
    m: DesktopModel,
    onOpenSubscriptions: () -> Unit = {},
) {
    val profiles by m.profiles.state.collectAsState()
    val settings by m.settings.settings.collectAsState()
    val pinging by m.pinging.collectAsState()
    val pingProgress by m.pingProgress.collectAsState()
    val pingingNodeIds by m.pingingNodeIds.collectAsState()
    val status by m.collectUiStatus()
    val switching by m.switching.collectAsState()
    val activeNode by m.activeNode.collectAsState()
    val activeLatency by m.activeLatency.collectAsState()

    val query by m.serverQuery.collectAsState()
    val sourceFilter by m.serverSourceFilter.collectAsState()
    val autoOnly by m.serverAutoOnly.collectAsState()
    val groupByCountry by m.serverGroupByCountry.collectAsState()

    val compact = LocalCompactLayout.current
    val russian = m.strings.russian
    val europeLabel = m.strings.get(R.string.servers_country_europe)
    val otherLabel = m.strings.get(R.string.servers_country_other)
    val manualLabel = m.strings.get(R.string.servers_group_manual)

    val visibleNodes = remember(profiles.nodes, profiles.subscriptions) { profiles.visibleNodes }
    val sources = remember(profiles.subscriptions) {
        profiles.subscriptions.associate { it.id to (it.remoteTitle ?: it.name) }
    }

    // Use v1.1.0 ServerFilter directly for persisted multi-select protocol & country facets.
    val availableProtocols = remember(visibleNodes) {
        val counts = visibleNodes.groupingBy { it.protocol }.eachCount()
        ServerFilter.availableProtocols(visibleNodes)
            .sortedWith(compareByDescending<Protocol> { counts[it] ?: 0 }.thenBy { it.label })
    }
    val activeProtocols = remember(visibleNodes, settings.serverFilterProtocols) {
        ServerFilter.resolveProtocols(visibleNodes, settings.serverFilterProtocols)
    }
    val activeCountries = remember(visibleNodes, settings.serverFilterCountries) {
        ServerFilter.resolveCountries(visibleNodes, settings.serverFilterCountries)
    }
    val subscriptionCountries = remember(visibleNodes, profiles.latencies, russian, europeLabel, otherLabel) {
        ServerListHelpers.summarizeCountries(
            nodes = visibleNodes,
            latencies = profiles.latencies,
            russian = russian,
            europeLabel = europeLabel,
            otherLabel = otherLabel,
            subscriptionOnly = true,
        )
    }

    val autoCount = remember(visibleNodes) { visibleNodes.count { it.group != null } }
    val availableSources = remember(visibleNodes, sources, manualLabel) {
        val counts = LinkedHashMap<String, Int>()
        for (node in visibleNodes) {
            val key = node.subscriptionId ?: MANUAL_SOURCE_FILTER
            counts[key] = (counts[key] ?: 0) + 1
        }
        counts.entries.map { (key, count) ->
            val title = if (key == MANUAL_SOURCE_FILTER) manualLabel else sources[key] ?: manualLabel
            SourceBucket(key, title, count)
        }
    }

    // Clear stale transient filters automatically after a subscription refresh.
    LaunchedEffect(availableSources, sourceFilter) {
        if (sourceFilter != null && availableSources.none { it.filterKey == sourceFilter }) m.setServerSourceFilter(null)
    }
    LaunchedEffect(autoCount, autoOnly) {
        if (autoOnly && autoCount == 0) m.setServerAutoOnly(false)
    }

    val latenciesForSort = if (settings.serverSort == ServerSort.Latency || settings.serverSort == ServerSort.Protocol) {
        profiles.latencies
    } else {
        emptyMap()
    }
    val sortedNodes = remember(
        visibleNodes,
        query,
        settings.serverFilterProtocols,
        settings.serverFilterCountries,
        settings.serverFilterCountryMode,
        settings.serverSort,
        sourceFilter,
        autoOnly,
        sources,
        russian,
        latenciesForSort,
    ) {
        m.filteredServers(
            nodes = visibleNodes,
            query = query,
            appSettings = settings,
            latencies = latenciesForSort,
            sourceFilter = sourceFilter,
            autoOnly = autoOnly,
            sources = sources,
        )
    }

    var collapsedCountries by remember { mutableStateOf<Set<String>>(emptySet()) }
    val groupedEntries = remember(groupByCountry, sortedNodes, profiles.latencies, collapsedCountries, russian, europeLabel, otherLabel) {
        if (!groupByCountry) emptyList()
        else ServerListHelpers.buildGroupedEntries(sortedNodes, profiles.latencies, collapsedCountries, russian, europeLabel, otherLabel)
    }

    val running = status.state in listOf("connected", "connecting", "disconnecting")
    val connectedNodeId = if (status.state == "connected") activeNode?.id ?: status.nodeId else null
    val missingActiveServer = running && (
        activeNode == null || visibleNodes.none { it.id == (activeNode?.id ?: status.nodeId) }
    )
    val selectedNode = remember(visibleNodes, profiles.selectedNodeId, activeNode, running, status.nodeId) {
        if (running) activeNode ?: visibleNodes.firstOrNull { it.id == status.nodeId }
        else visibleNodes.firstOrNull { it.id == profiles.selectedNodeId }
    }
    val selectedNodeLatency = remember(selectedNode, activeLatency, profiles.latencies, running) {
        if (selectedNode == null) null
        else if (running && activeLatency?.nodeId == selectedNode.id) activeLatency
        else profiles.latencies[selectedNode.id]
    }

    val filteringNodes = query.isNotBlank() ||
        activeProtocols.isNotEmpty() ||
        activeCountries.isNotEmpty() ||
        sourceFilter != null ||
        autoOnly
    val hasResettableState = filteringNodes || settings.serverSort != ServerSort.Default
    val reachableCount = remember(sortedNodes, profiles.latencies) {
        sortedNodes.count { node ->
            val r = profiles.latencies[node.id]
            r != null && !r.failed && r.millis > 0
        }
    }

    val list = rememberLazyListState()
    val frameProbe = LocalUiFrameProbe.current
    DisposableEffect(list, frameProbe) {
        frameProbe?.servers = list
        onDispose { frameProbe?.servers = null }
    }

    val coroutineScope = rememberCoroutineScope()
    var pendingScrollToNodeId by remember { mutableStateOf<String?>(null) }
    var pendingFastestForSeq by remember { mutableStateOf<Long?>(null) }
    val currentSortedNodes by rememberUpdatedState(sortedNodes)
    val currentGroupByCountry by rememberUpdatedState(groupByCountry)

    // Race-free Fastest-after-ping: wait for the exact ping sweep sequence to finish.
    LaunchedEffect(pendingFastestForSeq) {
        val targetSeq = pendingFastestForSeq ?: return@LaunchedEffect
        m.completedPingSequence.first { it >= targetSeq }
        pendingFastestForSeq = null
        val best = m.selectFastestMatch(currentSortedNodes)
        if (best != null) {
            if (currentGroupByCountry) {
                val code = WorldMap.countryCodeOf(best.name) ?: OTHER_COUNTRY_FILTER
                if (code in collapsedCountries) collapsedCountries = collapsedCountries - code
            }
            pendingScrollToNodeId = best.id
        }
    }

    // Complete deferred scroll after filter reset, Fastest pick, or country uncollapse.
    LaunchedEffect(pendingScrollToNodeId, sortedNodes, groupedEntries, groupByCountry) {
        val targetId = pendingScrollToNodeId ?: return@LaunchedEffect
        val targetIndex = if (groupByCountry) {
            groupedEntries.indexOfFirst { it is ServerListEntry.NodeRow && it.node.id == targetId }
        } else {
            sortedNodes.indexOfFirst { it.id == targetId }
        }
        if (targetIndex >= 0) {
            pendingScrollToNodeId = null
            list.animateScrollToItem(targetIndex)
        }
    }

    fun jumpToSelected() {
        val target = selectedNode ?: return
        if (visibleNodes.none { it.id == target.id }) return
        if (groupByCountry) {
            val code = WorldMap.countryCodeOf(target.name) ?: OTHER_COUNTRY_FILTER
            if (code in collapsedCountries) collapsedCountries = collapsedCountries - code
        }
        val visibleIndex = if (groupByCountry) {
            groupedEntries.indexOfFirst { it is ServerListEntry.NodeRow && it.node.id == target.id }
        } else {
            sortedNodes.indexOfFirst { it.id == target.id }
        }
        if (visibleIndex >= 0) {
            coroutineScope.launch { list.animateScrollToItem(visibleIndex) }
        } else {
            m.resetServerFilters(clearQuery = true)
            pendingScrollToNodeId = target.id
        }
    }

    fun handleFastestClick() {
        val best = m.selectFastestMatch(sortedNodes)
        if (best != null) {
            pendingFastestForSeq = null
            if (groupByCountry) {
                val code = WorldMap.countryCodeOf(best.name) ?: OTHER_COUNTRY_FILTER
                if (code in collapsedCountries) collapsedCountries = collapsedCountries - code
            }
            pendingScrollToNodeId = best.id
        } else if (sortedNodes.isNotEmpty()) {
            val seq = m.pingAndTrack()
            if (seq > 0L) pendingFastestForSeq = seq
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ServersHeaderIsland(
            m = m,
            settings = settings,
            compact = compact,
            totalCount = visibleNodes.size,
            shownCount = sortedNodes.size,
            sourcesCount = profiles.subscriptions.size,
            filteringNodes = filteringNodes,
            hasResettableState = hasResettableState,
            query = query,
            pinging = pinging,
            activeProtocols = activeProtocols,
            availableProtocols = availableProtocols,
            activeCountries = activeCountries,
            subscriptionCountries = subscriptionCountries,
            groupByCountry = groupByCountry,
            sourceFilter = sourceFilter,
            availableSources = availableSources,
            autoOnly = autoOnly,
            autoCount = autoCount,
            selectedNode = selectedNode,
            selectedConnected = selectedNode != null && selectedNode.id == connectedNodeId,
            selectedLatency = selectedNodeLatency,
            canActOnMatches = sortedNodes.isNotEmpty(),
            onJumpSelected = ::jumpToSelected,
            onSearch = m::searchServers,
            onPing = {
                pendingFastestForSeq = null
                m.ping()
            },
            onCancelPing = {
                pendingFastestForSeq = null
                m.cancelPing()
            },
            onFastest = ::handleFastestClick,
            onSortChange = m::setServerSort,
            onToggleCountry = m::toggleCountryFilter,
            onCountryModeChange = m::setCountryFilterMode,
            onCountrySortChange = m::setCountryFilterSort,
            onClearCountries = m::clearCountryFilter,
            onToggleGroupByCountry = { m.setServerGroupByCountry(!groupByCountry) },
            onToggleProtocol = m::toggleProtocolFilter,
            onSourceFilterChange = m::setServerSourceFilter,
            onToggleAutoOnly = { m.setServerAutoOnly(!autoOnly) },
            onClearFilters = { m.resetServerFilters(clearQuery = true) },
        )

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .glass(PanelShape, glassTint())
                .testTag("server-panel"),
        ) {
            Column(Modifier.fillMaxSize()) {
                ServerListStatusBar(
                    m = m,
                    totalCount = visibleNodes.size,
                    shownCount = sortedNodes.size,
                    filteringNodes = filteringNodes,
                    reachableCount = reachableCount,
                    pinging = pinging,
                    pingProgress = pingProgress,
                )

                // Fixed-height progress strip so starting/stopping latency sweeps never shifts rows.
                Box(Modifier.fillMaxWidth().height(2.dp)) {
                    if (pinging) {
                        val progress = pingProgress
                        if (progress != null && progress.second > 0 && progress.first > 0) {
                            LinearProgressIndicator(
                                progress = { (progress.first.toFloat() / progress.second.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            LinearProgressIndicator(Modifier.fillMaxSize())
                        }
                    } else {
                        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                    }
                }

                AnimatedVisibility(
                    visible = missingActiveServer,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    MissingActiveServerBanner(m)
                }

                when {
                    visibleNodes.isEmpty() -> ServersEmptyPanel(
                        icon = Icons.Rounded.Dns,
                        title = m.strings.get(R.string.servers_empty),
                        hint = m.strings.get(R.string.servers_empty_hint),
                        actionLabel = m.strings.get(R.string.servers_open_subscriptions),
                        actionIcon = Icons.Rounded.Cloud,
                        actionTag = "servers-empty-subscriptions",
                        onAction = onOpenSubscriptions,
                    )
                    sortedNodes.isEmpty() -> ServersEmptyPanel(
                        icon = Icons.Rounded.SearchOff,
                        title = m.strings.get(R.string.servers_empty_filtered),
                        hint = m.strings.get(R.string.servers_empty_filtered_hint),
                        actionLabel = if (hasResettableState) m.strings.get(R.string.servers_filter_clear) else null,
                        actionIcon = Icons.Rounded.FilterAltOff,
                        actionTag = "servers-empty-reset",
                        onAction = { m.resetServerFilters(clearQuery = true) },
                    )
                    else -> Box(Modifier.weight(1f).fillMaxWidth()) {
                        LazyColumn(
                            state = list,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(end = 12.dp)
                                .testTag("server-list"),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (groupByCountry) {
                                items(
                                    items = groupedEntries,
                                    key = { it.key },
                                    contentType = { it.contentType },
                                ) { entry ->
                                    when (entry) {
                                        is ServerListEntry.CountryHeader -> CountrySectionHeaderRow(
                                            m = m,
                                            bucket = entry.bucket,
                                            collapsed = entry.collapsed,
                                            onToggle = {
                                                val k = entry.bucket.filterKey
                                                collapsedCountries = if (k in collapsedCountries) collapsedCountries - k else collapsedCountries + k
                                            },
                                        )
                                        is ServerListEntry.NodeRow -> {
                                            val node = entry.node
                                            ServerRowItem(
                                                m = m,
                                                node = node,
                                                selected = node.id == profiles.selectedNodeId,
                                                connected = node.id == connectedNodeId,
                                                switching = switching,
                                                latency = profiles.latencies[node.id],
                                                isPingingNode = node.id in pingingNodeIds,
                                                source = node.subscriptionId?.let { sources[it] },
                                                compact = compact,
                                                onSelect = {
                                                    pendingFastestForSeq = null
                                                    m.selectNode(node.id)
                                                },
                                                onPingNode = { m.pingNode(node.id) },
                                                onDeleteNode = if (node.subscriptionId == null) ({ m.removeNode(node.id) }) else null,
                                            )
                                        }
                                    }
                                }
                            } else {
                                items(
                                    items = sortedNodes,
                                    key = { it.id },
                                    contentType = { "server" },
                                ) { node ->
                                    ServerRowItem(
                                        m = m,
                                        node = node,
                                        selected = node.id == profiles.selectedNodeId,
                                        connected = node.id == connectedNodeId,
                                        switching = switching,
                                        latency = profiles.latencies[node.id],
                                        isPingingNode = node.id in pingingNodeIds,
                                        source = node.subscriptionId?.let { sources[it] },
                                        compact = compact,
                                        onSelect = {
                                            pendingFastestForSeq = null
                                            m.selectNode(node.id)
                                        },
                                        onPingNode = { m.pingNode(node.id) },
                                        onDeleteNode = if (node.subscriptionId == null) ({ m.removeNode(node.id) }) else null,
                                    )
                                }
                            }
                        }
                        VerticalScrollbar(
                            rememberScrollbarAdapter(list),
                            Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

/* ── Unified Compact Header Island ────────────────────────────────────────────────────────── */

@Composable
private fun ServersHeaderIsland(
    m: DesktopModel,
    settings: AppSettings,
    compact: Boolean,
    totalCount: Int,
    shownCount: Int,
    sourcesCount: Int,
    filteringNodes: Boolean,
    hasResettableState: Boolean,
    query: String,
    pinging: Boolean,
    activeProtocols: Set<Protocol>,
    availableProtocols: List<Protocol>,
    activeCountries: Set<String>,
    subscriptionCountries: List<CountryBucket>,
    groupByCountry: Boolean,
    sourceFilter: String?,
    availableSources: List<SourceBucket>,
    autoOnly: Boolean,
    autoCount: Int,
    selectedNode: ProxyNode?,
    selectedConnected: Boolean,
    selectedLatency: LatencyResult?,
    canActOnMatches: Boolean,
    onJumpSelected: () -> Unit,
    onSearch: (String) -> Unit,
    onPing: () -> Unit,
    onCancelPing: () -> Unit,
    onFastest: () -> Unit,
    onSortChange: (ServerSort) -> Unit,
    onToggleCountry: (String) -> Unit,
    onCountryModeChange: (CountryFilterMode) -> Unit,
    onCountrySortChange: (CountryFilterSort) -> Unit,
    onClearCountries: () -> Unit,
    onToggleGroupByCountry: () -> Unit,
    onToggleProtocol: (Protocol) -> Unit,
    onSourceFilterChange: (String?) -> Unit,
    onToggleAutoOnly: () -> Unit,
    onClearFilters: () -> Unit,
) {
    val kickerText = if (filteringNodes) {
        m.strings.get(R.string.servers_filtered_count, shownCount, totalCount)
    } else {
        m.strings.get(
            R.string.servers_subtitle,
            m.strings.plural(R.plurals.servers, totalCount),
            m.strings.plural(R.plurals.sources, sourcesCount),
        )
    }
    val headerModifier = if (compact) {
        Modifier
            .fillMaxWidth()
            .testTag("page-header")
            .glass(PanelShape, glassTint())
            .padding(horizontal = 14.dp, vertical = 12.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .height(RegularPageHeaderHeight)
            .testTag("page-header")
            .glass(PanelShape, glassTint())
            .padding(horizontal = 20.dp, vertical = 14.dp)
    }
    val controlHeight = if (compact) 42.dp else 44.dp

    BoxWithConstraints(headerModifier) {
        val narrow = compact || maxWidth < 680.dp
        val titleStyle = when {
            compact -> MaterialTheme.typography.displaySmall.copy(fontSize = 22.sp, lineHeight = 26.sp)
            maxWidth < 760.dp -> MaterialTheme.typography.displaySmall.copy(fontSize = 26.sp, lineHeight = 30.sp)
            else -> MaterialTheme.typography.displaySmall.copy(fontSize = 30.sp, lineHeight = 34.sp)
        }

        Column(
            Modifier.fillMaxWidth().then(if (!compact) Modifier.fillMaxHeight() else Modifier),
            verticalArrangement = if (compact) Arrangement.spacedBy(9.dp) else Arrangement.SpaceBetween,
        ) {
            // Row 1: Title + Counts + Active/Selected Server Quick-Jump Pill
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Kicker(
                        kickerText,
                        color = if (filteringNodes) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        m.strings.get(R.string.servers_title),
                        Modifier.testTag("page-title"),
                        style = titleStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (selectedNode != null) {
                    SelectedServerJumpPill(
                        m = m,
                        node = selectedNode,
                        connected = selectedConnected,
                        latency = selectedLatency,
                        compact = narrow,
                        onClick = onJumpSelected,
                    )
                }
            }

            // Row 2: Search field + Fastest + Stop (when pinging) + Ping/Restart (exact matching heights!)
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GlassField(
                    value = query,
                    onValueChange = onSearch,
                    modifier = Modifier.weight(1f).testTag("server-search"),
                    placeholder = m.strings.get(R.string.servers_search_placeholder),
                    leading = Icons.Rounded.Search,
                    singleLineHeight = controlHeight,
                    textStyle = MaterialTheme.typography.bodyMedium,
                    trailing = if (query.isNotEmpty()) {
                        {
                            PanelIconButton(
                                icon = Icons.Rounded.Close,
                                contentDescription = m.strings.get(R.string.action_clear),
                                modifier = Modifier.testTag("server-search-clear"),
                                size = 28.dp,
                            ) { onSearch("") }
                        }
                    } else null,
                )

                FastestActionButton(
                    m = m,
                    height = controlHeight,
                    iconOnly = narrow,
                    enabled = canActOnMatches,
                    onClick = onFastest,
                )

                if (pinging) {
                    CancelPingButton(
                        m = m,
                        height = controlHeight,
                        onClick = onCancelPing,
                    )
                }

                PingActionButton(
                    label = m.strings.get(if (pinging) R.string.servers_ping_restart else R.string.servers_ping_action),
                    icon = if (pinging) Icons.Rounded.Refresh else Icons.Rounded.Bolt,
                    height = controlHeight,
                    enabled = canActOnMatches,
                    compact = narrow,
                    modifier = Modifier.testTag("ping-servers"),
                    onClick = onPing,
                )
            }

            // Row 3: Unified Filter & Sort Strip (v1.1.0 ServerFilter + grouping + feathered edges)
            ServersFilterBar(
                m = m,
                settings = settings,
                activeProtocols = activeProtocols,
                availableProtocols = availableProtocols,
                activeCountries = activeCountries,
                subscriptionCountries = subscriptionCountries,
                groupByCountry = groupByCountry,
                sourceFilter = sourceFilter,
                availableSources = availableSources,
                autoOnly = autoOnly,
                autoCount = autoCount,
                hasActiveFilter = hasResettableState,
                onSortChange = onSortChange,
                onToggleCountry = onToggleCountry,
                onCountryModeChange = onCountryModeChange,
                onCountrySortChange = onCountrySortChange,
                onClearCountries = onClearCountries,
                onToggleGroupByCountry = onToggleGroupByCountry,
                onToggleProtocol = onToggleProtocol,
                onSourceFilterChange = onSourceFilterChange,
                onToggleAutoOnly = onToggleAutoOnly,
                onClearFilters = onClearFilters,
            )
        }
    }
}

@Composable
private fun SelectedServerJumpPill(
    m: DesktopModel,
    node: ProxyNode,
    connected: Boolean,
    latency: LatencyResult?,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val light = isLightTheme()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    val container by animateColorAsState(
        when {
            connected -> scheme.primaryContainer.copy(alpha = if (light) 0.85f else 0.65f)
            hovered -> scheme.onSurface.copy(alpha = if (light) 0.10f else 0.12f)
            else -> scheme.onSurface.copy(alpha = if (light) 0.06f else 0.08f)
        },
        colorTween(),
        label = "selected-jump-bg",
    )
    val contentColor = if (connected) scheme.onPrimaryContainer else scheme.onSurface

    YumiTooltipArea(
        text = m.strings.get(R.string.servers_jump_selected_tooltip),
        position = TooltipPosition.LeftCenter,
        gap = 10.dp,
        tooltipTag = "servers-selected-tooltip",
    ) {
        Row(
            Modifier
                .testTag("servers-selected-pill")
                .widthIn(max = if (compact) 210.dp else 320.dp)
                .pressMorph(interaction)
                .clip(PillShape)
                .background(container)
                .then(
                    if (connected) Modifier.border(1.dp, scheme.primary.copy(alpha = 0.5f), PillShape)
                    else Modifier,
                )
                .hoverable(interaction)
                .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            StateDot(if (connected) semantic.connected else scheme.primary, size = 7.dp)
            Text(
                rememberEmojiText(node.name, 13.sp),
                Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelLarge,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val aliveMs = latency?.takeIf { !it.failed && it.millis > 0 }?.millis
            if (aliveMs != null && !compact) {
                val pingColor = latencyColor(aliveMs, semantic)
                Text(
                    m.strings.get(R.string.servers_latency_value, aliveMs),
                    style = MonoStyle.copy(fontSize = 11.5.sp),
                    color = pingColor,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun FastestActionButton(
    m: DesktopModel,
    height: Dp,
    iconOnly: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val label = m.strings.get(R.string.servers_fastest)
    val tooltipText = m.strings.get(R.string.servers_fastest_tooltip)

    val container by animateColorAsState(
        when {
            !enabled -> scheme.onSurface.copy(alpha = 0.05f)
            hovered -> scheme.primaryContainer.copy(alpha = if (light) 0.96f else 0.84f)
            else -> scheme.primaryContainer.copy(alpha = if (light) 0.78f else 0.62f)
        },
        colorTween(),
        label = "fastest-bg",
    )
    val fg = if (enabled) scheme.onPrimaryContainer else scheme.onSurfaceVariant.copy(alpha = 0.45f)

    YumiTooltipArea(
        text = tooltipText,
        position = TooltipPosition.BelowEndAligned,
        tooltipTag = "servers-fastest-tooltip",
    ) {
        Row(
            Modifier
                .height(height)
                .then(if (iconOnly) Modifier.width(height) else Modifier)
                .testTag("fastest-server")
                .semantics { contentDescription = label }
                .pressMorph(interaction, enabled)
                .clip(PillShape)
                .background(container)
                .hoverable(interaction)
                .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = if (iconOnly) 0.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            Icon(Icons.Rounded.ElectricBolt, null, Modifier.size(17.dp), tint = fg)
            if (!iconOnly) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = fg, maxLines = 1)
            }
        }
    }
}

@Composable
private fun CancelPingButton(
    m: DesktopModel,
    height: Dp,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val label = m.strings.get(R.string.servers_ping_stop)
    val bg by animateColorAsState(
        if (hovered) scheme.errorContainer.copy(alpha = 0.85f) else scheme.onSurface.copy(alpha = 0.09f),
        colorTween(),
        label = "cancel-ping-bg",
    )
    val fg by animateColorAsState(
        if (hovered) scheme.onErrorContainer else scheme.onSurface,
        colorTween(),
        label = "cancel-ping-fg",
    )

    YumiTooltipArea(
        text = label,
        position = TooltipPosition.BelowEndAligned,
    ) {
        Box(
            Modifier
                .size(height)
                .testTag("ping-cancel")
                .semantics { contentDescription = label }
                .pressMorph(interaction)
                .clip(CircleShape)
                .background(bg)
                .hoverable(interaction)
                .clickable(interaction, indication = null, role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Stop, null, Modifier.size(19.dp), tint = fg)
        }
    }
}

@Composable
private fun PingActionButton(
    label: String,
    icon: ImageVector,
    height: Dp,
    enabled: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val corner by animateDpAsState(if (pressed && enabled) 22.dp else 16.dp, Springs.press(), label = "ping-corner")
    val container by animateColorAsState(
        if (enabled) scheme.primary else scheme.onSurface.copy(alpha = 0.10f),
        colorTween(),
        label = "ping-bg",
    )
    val content by animateColorAsState(
        if (enabled) scheme.onPrimary else scheme.onSurfaceVariant.copy(alpha = 0.45f),
        colorTween(),
        label = "ping-fg",
    )
    Row(
        modifier
            .height(height)
            .pressMorph(interaction, enabled)
            .clip(RoundedCornerShape(corner))
            .background(container)
            .hoverable(interaction)
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (compact) 14.dp else 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(icon, null, Modifier.size(17.dp), tint = content)
        Text(label, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1)
    }
}

/* ── Server List Status Header, Banners & Empty States ────────────────────────────────────── */

@Composable
private fun ServerListStatusBar(
    m: DesktopModel,
    totalCount: Int,
    shownCount: Int,
    filteringNodes: Boolean,
    reachableCount: Int,
    pinging: Boolean,
    pingProgress: Pair<Int, Int>?,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 22.dp, end = 35.dp, top = 12.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Kicker(m.strings.get(R.string.servers_column_server))
        if (filteringNodes && totalCount > 0) {
            Text(
                m.strings.get(R.string.servers_filtered_count, shownCount, totalCount),
                style = MonoStyle.copy(fontSize = 11.sp),
                color = scheme.primary,
                maxLines = 1,
            )
        }
        if (reachableCount > 0) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(semantic.latencyFast.copy(alpha = if (isLightTheme()) 0.13f else 0.15f))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                StateDot(semantic.latencyFast, 5.dp)
                Text(
                    m.strings.get(R.string.servers_reachable_count, reachableCount),
                    style = MonoStyle.copy(fontSize = 10.5.sp),
                    color = semantic.latencyFast,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.weight(1f))
        if (pinging) {
            val progressText = if (pingProgress != null && pingProgress.second > 0) {
                m.strings.get(R.string.servers_ping_progress, pingProgress.first, pingProgress.second)
            } else {
                m.strings.get(R.string.servers_ping_measuring)
            }
            Text(
                progressText,
                Modifier.testTag("servers-ping-status"),
                style = MonoStyle.copy(fontSize = 11.5.sp),
                color = scheme.primary,
                maxLines = 1,
            )
        } else {
            Kicker(m.strings.get(R.string.servers_column_latency))
        }
    }
}

@Composable
private fun MissingActiveServerBanner(m: DesktopModel) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("servers-missing-active-banner")
            .clip(RoundedCornerShape(16.dp))
            .background(scheme.tertiaryContainer.copy(alpha = if (light) 0.78f else 0.55f))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(32.dp)
                .clip(MaterialShapes.Cookie9Sided.toShape())
                .background(scheme.onTertiaryContainer.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Warning, null, Modifier.size(17.dp), tint = scheme.onTertiaryContainer)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                m.strings.get(R.string.servers_missing_active_title),
                style = MaterialTheme.typography.titleSmall,
                color = scheme.onTertiaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                m.strings.get(R.string.servers_missing_active_hint),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onTertiaryContainer.copy(alpha = 0.85f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ServersEmptyPanel(
    icon: ImageVector,
    title: String,
    hint: String,
    actionLabel: String?,
    actionIcon: ImageVector,
    actionTag: String,
    onAction: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
    ) {
        Box(
            Modifier
                .size(52.dp)
                .clip(MaterialShapes.Sunny.toShape())
                .background(scheme.primaryContainer.copy(alpha = if (isLightTheme()) 0.85f else 0.7f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(24.dp), tint = scheme.onPrimaryContainer)
        }
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(
            hint,
            Modifier.widthIn(max = 380.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null) {
            Spacer(Modifier.height(4.dp))
            QuietButton(actionLabel, Modifier.testTag(actionTag), icon = actionIcon, onClick = onAction)
        }
    }
}

/* ── Country Section Header (Grouped Mode) ────────────────────────────────────────────────── */

@Composable
private fun CountrySectionHeaderRow(
    m: DesktopModel,
    bucket: CountryBucket,
    collapsed: Boolean,
    onToggle: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        scheme.onSurface.copy(alpha = if (hovered) 0.09f else 0.055f),
        colorTween(),
        label = "country-header-bg",
    )
    val label = if (bucket.flag.isNotEmpty()) "${bucket.flag} ${bucket.displayName}" else bucket.displayName

    Row(
        Modifier
            .fillMaxWidth()
            .testTag("country-header-${bucket.filterKey}")
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            if (collapsed) Icons.Rounded.ChevronRight else Icons.Rounded.ExpandMore,
            null,
            Modifier.size(18.dp),
            tint = scheme.onSurfaceVariant,
        )
        Text(
            rememberEmojiText(label, 14.sp),
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (bucket.bestLatencyMs != null) {
            Text(
                m.strings.get(R.string.servers_latency_value, bucket.bestLatencyMs),
                style = MonoStyle.copy(fontSize = 11.5.sp),
                color = latencyColor(bucket.bestLatencyMs, semantic),
                maxLines = 1,
            )
        }
        Text(
            bucket.count.toString(),
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(scheme.onSurface.copy(alpha = 0.08f))
                .padding(horizontal = 7.dp, vertical = 2.dp),
            style = MonoStyle.copy(fontSize = 11.sp),
            color = scheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/* ── Redesigned High-Scanability Server Row ───────────────────────────────────────────────── */

@Composable
private fun ServerRowItem(
    m: DesktopModel,
    node: ProxyNode,
    selected: Boolean,
    connected: Boolean,
    switching: Boolean,
    latency: LatencyResult?,
    isPingingNode: Boolean,
    source: String?,
    compact: Boolean,
    onSelect: () -> Unit,
    onPingNode: () -> Unit,
    onDeleteNode: (() -> Unit)?,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val light = isLightTheme()
    val rowShape = RoundedCornerShape(18.dp)
    val isSwitchingToThis = switching && selected && !connected

    val parsed = remember(node) { ServerListHelpers.parseBadges(node) }
    val secondaryLine = remember(parsed.techTags, source) {
        buildList {
            addAll(parsed.techTags)
            if (!source.isNullOrBlank()) add(source)
        }.joinToString(" · ")
    }

    val rowBg by animateColorAsState(
        when {
            selected && connected -> scheme.primaryContainer.copy(alpha = if (light) 0.56f else 0.42f)
            selected -> scheme.primary.copy(alpha = if (light) 0.12f else 0.15f)
            hovered -> scheme.onSurface.copy(alpha = if (light) 0.055f else 0.065f)
            connected -> semantic.connected.copy(alpha = if (light) 0.05f else 0.06f)
            else -> Color.Transparent
        },
        colorTween(),
        label = "server-row-bg",
    )
    // Only the single selected card wears an active border ring — never duplicate it on a
    // connected-but-unselected card when selectedId != connectedId (e.g. during switch/retry).
    val activeRing = when {
        selected && connected -> scheme.primary.copy(alpha = if (light) 0.65f else 0.70f)
        selected -> scheme.primary.copy(alpha = if (light) 0.50f else 0.54f)
        else -> null
    }
    val radioOutlineColor = when {
        hovered -> scheme.primary.copy(alpha = 0.80f)
        else -> scheme.onSurfaceVariant.copy(alpha = if (light) 0.50f else 0.55f)
    }

    Row(
        Modifier
            .fillMaxWidth()
            .testTag("server-card-${node.id}")
            .semantics { this.selected = selected }
            .clip(rowShape)
            .background(rowBg)
            .then(if (activeRing != null) Modifier.border(1.5.dp, activeRing, rowShape) else Modifier)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = if (compact) 10.dp else 13.dp, vertical = if (compact) 9.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 12.dp),
    ) {
        // Left: Strictly single-selection radio indicator (switching spinner while hot-swapping).
        Box(
            Modifier
                .size(22.dp)
                .testTag(
                    when {
                        isSwitchingToThis -> "server-switching-indicator-${node.id}"
                        selected -> "server-selected-indicator-${node.id}"
                        else -> "server-unselected-indicator-${node.id}"
                    },
                )
                .clip(CircleShape)
                .then(
                    when {
                        isSwitchingToThis -> Modifier.background(scheme.primaryContainer)
                        selected && connected -> Modifier.background(semantic.connected)
                        selected -> Modifier.background(scheme.primary)
                        else -> Modifier.border(1.75.dp, radioOutlineColor, CircleShape)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            when {
                isSwitchingToThis -> LoadingIndicator(Modifier.size(14.dp), color = scheme.primary)
                selected -> Icon(
                    Icons.Rounded.Check,
                    m.strings.get(if (connected) R.string.servers_badge_connected else R.string.servers_badge_selected),
                    Modifier.size(14.dp),
                    tint = if (connected) semantic.onConnected else scheme.onPrimary,
                )
            }
        }

        // Center: Name + Connected/Switching badge on Line 1, Structured Micro-Badges + Meta on Line 2
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    rememberEmojiText(node.name, if (compact) 14.sp else 15.sp),
                    Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = if (compact) 13.5.sp else 14.5.sp,
                        lineHeight = 19.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    ),
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isSwitchingToThis) {
                    Row(
                        Modifier
                            .testTag("server-switching-badge-${node.id}")
                            .clip(PillShape)
                            .background(scheme.primaryContainer.copy(alpha = if (light) 0.85f else 0.65f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        StateDot(scheme.primary, 5.dp)
                        Text(
                            m.strings.get(R.string.servers_badge_switching),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = scheme.onPrimaryContainer,
                            maxLines = 1,
                        )
                    }
                }
                if (connected) {
                    Row(
                        Modifier
                            .testTag("server-connected-badge-${node.id}")
                            .clip(PillShape)
                            .background(
                                semantic.connected.copy(
                                    alpha = if (selected) {
                                        if (light) 0.16f else 0.22f
                                    } else {
                                        if (light) 0.11f else 0.15f
                                    },
                                ),
                            )
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        StateDot(semantic.connected, 5.dp)
                        Text(
                            m.strings.get(R.string.servers_badge_connected),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = semantic.connected,
                            maxLines = 1,
                        )
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                ServerProtocolBadge(node.protocol)

                if (parsed.autoBadge != null) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(scheme.tertiaryContainer.copy(alpha = if (light) 0.80f else 0.58f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            Icons.Rounded.AutoAwesome,
                            null,
                            Modifier.size(11.dp),
                            tint = scheme.onTertiaryContainer,
                        )
                        Text(
                            parsed.autoBadge,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = scheme.onTertiaryContainer,
                            maxLines = 1,
                        )
                    }
                }

                if (parsed.insecureTls) {
                    Text(
                        m.strings.get(R.string.servers_no_verify_badge),
                        Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(scheme.errorContainer.copy(alpha = if (light) 0.85f else 0.62f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                        color = scheme.onErrorContainer,
                        maxLines = 1,
                    )
                }

                if (secondaryLine.isNotEmpty()) {
                    Text(
                        rememberEmojiText(secondaryLine, 11.sp),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                        color = scheme.onSurfaceVariant.copy(alpha = 0.86f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Right: Color-tiered Latency Pill + Inline Single-Node Ping + Optional Manual Delete
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            LatencyTierPill(
                m = m,
                result = latency,
                measuring = isPingingNode,
                modifier = Modifier.testTag("server-latency-${node.id}"),
            )

            RowActionCircleButton(
                icon = Icons.Rounded.Bolt,
                label = m.strings.get(R.string.servers_measure_latency),
                busy = isPingingNode,
                rowHovered = hovered,
                destructive = false,
                modifier = Modifier.testTag("server-ping-${node.id}"),
                onClick = onPingNode,
            )

            if (onDeleteNode != null) {
                RowActionCircleButton(
                    icon = Icons.Rounded.DeleteOutline,
                    label = m.strings.get(R.string.servers_delete),
                    busy = false,
                    rowHovered = hovered,
                    destructive = true,
                    modifier = Modifier.testTag("server-delete-${node.id}"),
                    onClick = onDeleteNode,
                )
            }
        }
    }
}

@Composable
private fun ServerProtocolBadge(protocol: Protocol) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val accent = protocol == Protocol.VLESS || protocol == Protocol.HYSTERIA2 || protocol == Protocol.TUIC
    val bg = if (accent) {
        scheme.primary.copy(alpha = if (light) 0.13f else 0.19f)
    } else {
        scheme.onSurface.copy(alpha = if (light) 0.08f else 0.12f)
    }
    val fg = if (accent) {
        if (light) scheme.primary else scheme.onPrimaryContainer
    } else {
        scheme.onSurfaceVariant
    }
    Text(
        protocol.label,
        Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(bg)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
        color = fg,
        maxLines = 1,
    )
}

@Composable
private fun LatencyTierPill(
    m: DesktopModel,
    result: LatencyResult?,
    measuring: Boolean,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalSemanticColors.current
    val light = isLightTheme()

    val (text, fg, bg, dotColor) = when {
        measuring -> LatencyPillStyle("", scheme.primary, scheme.primaryContainer.copy(alpha = if (light) 0.65f else 0.45f), null)
        result == null -> LatencyPillStyle(
            "—",
            semantic.latencyDead,
            scheme.onSurface.copy(alpha = if (light) 0.05f else 0.06f),
            null,
        )
        result.failed -> LatencyPillStyle(
            m.strings.get(R.string.servers_latency_failed),
            semantic.latencySlow,
            semantic.latencySlow.copy(alpha = if (light) 0.13f else 0.15f),
            null,
        )
        result.millis < 150 -> LatencyPillStyle(
            m.strings.get(R.string.servers_latency_value, result.millis),
            semantic.latencyFast,
            semantic.latencyFast.copy(alpha = if (light) 0.14f else 0.16f),
            semantic.latencyFast,
        )
        result.millis < 400 -> LatencyPillStyle(
            m.strings.get(R.string.servers_latency_value, result.millis),
            semantic.latencyMedium,
            semantic.latencyMedium.copy(alpha = if (light) 0.15f else 0.17f),
            semantic.latencyMedium,
        )
        else -> LatencyPillStyle(
            m.strings.get(R.string.servers_latency_value, result.millis),
            semantic.latencySlow,
            semantic.latencySlow.copy(alpha = if (light) 0.14f else 0.16f),
            semantic.latencySlow,
        )
    }

    Row(
        modifier
            .widthIn(min = 66.dp)
            .height(28.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        if (measuring) {
            LoadingIndicator(Modifier.size(14.dp), color = fg)
        } else {
            if (dotColor != null) {
                Box(Modifier.size(5.dp).clip(CircleShape).background(dotColor))
            }
            Text(
                text,
                style = MonoStyle.copy(fontSize = 12.sp),
                color = fg,
                maxLines = 1,
            )
        }
    }
}

private data class LatencyPillStyle(
    val text: String,
    val fg: Color,
    val bg: Color,
    val dot: Color?,
)

@Composable
private fun RowActionCircleButton(
    icon: ImageVector,
    label: String,
    busy: Boolean,
    rowHovered: Boolean,
    destructive: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val interaction = remember { MutableInteractionSource() }
    val buttonHovered by interaction.collectIsHoveredAsState()

    val bg by animateColorAsState(
        when {
            buttonHovered && destructive -> scheme.errorContainer.copy(alpha = if (light) 0.90f else 0.72f)
            buttonHovered -> scheme.primaryContainer.copy(alpha = if (light) 0.90f else 0.72f)
            rowHovered -> scheme.onSurface.copy(alpha = if (light) 0.08f else 0.10f)
            else -> scheme.onSurface.copy(alpha = if (light) 0.04f else 0.05f)
        },
        colorTween(),
        label = "node-action-bg",
    )
    val tint by animateColorAsState(
        when {
            busy -> scheme.primary
            buttonHovered && destructive -> scheme.onErrorContainer
            buttonHovered -> scheme.onPrimaryContainer
            rowHovered -> scheme.onSurface
            else -> scheme.onSurfaceVariant.copy(alpha = 0.72f)
        },
        colorTween(),
        label = "node-action-fg",
    )

    YumiTooltipArea(
        text = label,
        position = TooltipPosition.AboveEndAligned,
    ) {
        Box(
            modifier
                .size(28.dp)
                .semantics { contentDescription = label }
                .pressMorph(interaction, !busy)
                .clip(CircleShape)
                .background(bg)
                .hoverable(interaction)
                .clickable(interaction, indication = null, enabled = !busy, role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(15.dp), tint = tint)
        }
    }
}

internal fun latencyColor(millis: Int, semantic: MyDropSemanticColors): Color = when {
    millis < 150 -> semantic.latencyFast
    millis < 400 -> semantic.latencyMedium
    else -> semantic.latencySlow
}
