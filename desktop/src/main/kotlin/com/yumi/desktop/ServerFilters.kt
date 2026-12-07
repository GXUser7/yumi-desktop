package com.yumi.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CountryFilterMode
import com.mydrop.vpn.core.model.CountryFilterSort
import com.mydrop.vpn.core.model.Protocol
import com.mydrop.vpn.core.model.ServerSort
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.ui.components.rememberEmojiText
import com.mydrop.vpn.ui.theme.LocalSemanticColors
import com.mydrop.vpn.ui.theme.MonoStyle
import com.mydrop.vpn.ui.theme.MyDropSemanticColors

/* ── Unified Filter & Sort Strip (integrates v1.1.0 persisted ServerFilter + grouping) ────── */

/** Test-only hook allowing screenshot harnesses to render the Country popover open deterministically. */
internal val LocalInitialCountryMenuOpen = staticCompositionLocalOf { false }

@Composable
internal fun ServersFilterBar(
    m: DesktopModel,
    settings: AppSettings,
    activeProtocols: Set<Protocol>,
    availableProtocols: List<Protocol>,
    activeCountries: Set<String>,
    subscriptionCountries: List<CountryBucket>,
    groupByCountry: Boolean,
    sourceFilter: String?,
    availableSources: List<SourceBucket>,
    autoOnly: Boolean,
    autoCount: Int,
    hasActiveFilter: Boolean,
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
    val scroll = rememberScrollState()
    var sortMenuOpen by remember { mutableStateOf(false) }
    val initialCountryMenuOpen = LocalInitialCountryMenuOpen.current
    var countryMenuOpen by remember(initialCountryMenuOpen) { mutableStateOf(initialCountryMenuOpen) }
    var countryQuery by remember { mutableStateOf("") }
    var sourceMenuOpen by remember { mutableStateOf(false) }

    val russian = m.strings.russian
    val europeLabel = m.strings.get(R.string.servers_country_europe)
    val otherLabel = m.strings.get(R.string.servers_country_other)
    val countrySort = settings.serverFilterCountrySort
    val sortedCountries = remember(subscriptionCountries, countrySort, russian) {
        ServerListHelpers.sortCountries(subscriptionCountries, countrySort, russian)
    }

    val sort = settings.serverSort
    val sortLabel = m.strings.get(sort.labelRes)
    val selectedSource = remember(availableSources, sourceFilter) {
        sourceFilter?.let { key -> availableSources.firstOrNull { it.filterKey == key } }
    }
    val singleSelectedCountry = remember(subscriptionCountries, activeCountries) {
        if (activeCountries.size == 1) {
            val code = activeCountries.first()
            subscriptionCountries.firstOrNull { it.code == code }
        } else null
    }

    val showCountries = subscriptionCountries.isNotEmpty() || groupByCountry
    val showSources = availableSources.size > 1
    val dropdownCount = 1 + (if (showCountries) 1 else 0) + (if (showSources) 1 else 0)
    val hasToggleChips = autoCount > 0 || availableProtocols.size > 1

    Row(
        Modifier
            .fillMaxWidth()
            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
            .drawWithContent {
                drawContent()
                val fadeWidth = 24.dp.toPx()
                if (scroll.canScrollBackward) {
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, Color.Black),
                            startX = 0f,
                            endX = fadeWidth,
                        ),
                        size = Size(fadeWidth, size.height),
                        blendMode = BlendMode.DstIn,
                    )
                }
                if (scroll.canScrollForward) {
                    val startX = (size.width - fadeWidth).coerceAtLeast(0f)
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Black, Color.Transparent),
                            startX = startX,
                            endX = size.width,
                        ),
                        topLeft = Offset(startX, 0f),
                        size = Size(fadeWidth, size.height),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
            .horizontalScroll(scroll)
            .testTag("servers-filter-bar"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Connected group of dropdown triggers (10dp outer / 4dp inner seam, 2dp gap)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            // 1. Sort dropdown trigger
            Box {
                DropdownTriggerButton(
                    label = sortLabel,
                    selected = sort != ServerSort.Default,
                    leadingIcon = Icons.Rounded.SwapVert,
                    shape = connectedSegmentShape(0, dropdownCount, outer = 10.dp, inner = 4.dp),
                    modifier = Modifier.testTag("sort-servers"),
                    onClick = { sortMenuOpen = true },
                )
                DropdownMenu(
                    expanded = sortMenuOpen,
                    onDismissRequest = { sortMenuOpen = false },
                    shape = RoundedCornerShape(18.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    ServerSort.entries.forEach { option ->
                        val chosen = option == sort
                        DropdownMenuItem(
                            modifier = Modifier.testTag("servers-sort-${option.name.lowercase()}"),
                            text = {
                                Text(
                                    m.strings.get(option.labelRes),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                )
                            },
                            trailingIcon = if (chosen) {
                                { Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) }
                            } else null,
                            onClick = {
                                sortMenuOpen = false
                                onSortChange(option)
                            },
                        )
                    }
                }
            }

            // 2. Countries multi-select Include/Exclude filter + Group-by-country dropdown trigger
            if (showCountries) {
                Box {
                    val excludePrefix = if (settings.serverFilterCountryMode == CountryFilterMode.Exclude && activeCountries.isNotEmpty()) "≠ " else ""
                    val countryText = when {
                        singleSelectedCountry != null -> {
                            val flagPrefix = if (singleSelectedCountry.flag.isNotEmpty()) "${singleSelectedCountry.flag} " else ""
                            "$excludePrefix$flagPrefix${singleSelectedCountry.displayName}"
                        }
                        activeCountries.isNotEmpty() -> "$excludePrefix${m.strings.get(R.string.servers_filter_countries)} (${activeCountries.size})"
                        groupByCountry -> "${m.strings.get(R.string.servers_filter_countries)} · ${subscriptionCountries.size}"
                        else -> m.strings.get(R.string.servers_filter_countries)
                    }
                    val hasFlag = singleSelectedCountry?.flag?.isNotEmpty() == true
                    DropdownTriggerButton(
                        label = countryText,
                        selected = activeCountries.isNotEmpty() || groupByCountry,
                        leadingIcon = if (hasFlag) null else Icons.Rounded.Public,
                        emojiText = hasFlag,
                        shape = connectedSegmentShape(1, dropdownCount, outer = 10.dp, inner = 4.dp),
                        modifier = Modifier.testTag("country-filter-toggle"),
                        onClick = { countryMenuOpen = true },
                    )
                    DropdownMenu(
                        expanded = countryMenuOpen,
                        onDismissRequest = {
                            countryMenuOpen = false
                            countryQuery = ""
                        },
                        modifier = Modifier.widthIn(min = 292.dp, max = 340.dp).heightIn(max = 500.dp),
                        shape = RoundedCornerShape(18.dp),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        // Group-by-country collapsible sections toggle
                        DropdownMenuItem(
                            modifier = Modifier.testTag("servers-group-country-toggle"),
                            text = {
                                Text(
                                    m.strings.get(R.string.servers_group_by_country),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.ViewAgenda,
                                    null,
                                    Modifier.size(18.dp),
                                    tint = if (groupByCountry) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            trailingIcon = if (groupByCountry) {
                                { Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) }
                            } else null,
                            onClick = {
                                countryMenuOpen = false
                                countryQuery = ""
                                onToggleGroupByCountry()
                            },
                        )

                        if (sortedCountries.isNotEmpty()) {
                            HorizontalDivider(
                                Modifier.padding(vertical = 4.dp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                            )

                            // Recessed M3E SegmentedTrack for Include / Exclude mode
                            SegmentedTrack(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                SegmentedTrackItem(
                                    label = m.strings.get(R.string.servers_filter_country_mode_include),
                                    selected = settings.serverFilterCountryMode == CountryFilterMode.Include,
                                    modifier = Modifier.testTag("country-mode-include"),
                                    onClick = { onCountryModeChange(CountryFilterMode.Include) },
                                )
                                SegmentedTrackItem(
                                    label = m.strings.get(R.string.servers_filter_country_mode_exclude),
                                    selected = settings.serverFilterCountryMode == CountryFilterMode.Exclude,
                                    modifier = Modifier.testTag("country-mode-exclude"),
                                    onClick = { onCountryModeChange(CountryFilterMode.Exclude) },
                                )
                            }

                            // Country search input (10dp concentric rounded-rect, never PillShape)
                            GlassField(
                                value = countryQuery,
                                onValueChange = { countryQuery = it },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 4.dp)
                                    .testTag("country-filter-search"),
                                placeholder = m.strings.get(R.string.servers_filter_country_search_placeholder),
                                leading = Icons.Rounded.Search,
                                shape = RoundedCornerShape(10.dp),
                                singleLineHeight = 36.dp,
                                textStyle = MaterialTheme.typography.bodySmall,
                                trailing = if (countryQuery.isNotEmpty()) {
                                    {
                                        PanelIconButton(
                                            icon = Icons.Rounded.Close,
                                            contentDescription = m.strings.get(R.string.action_clear),
                                            modifier = Modifier.testTag("country-filter-search-clear"),
                                            size = 24.dp,
                                        ) { countryQuery = "" }
                                    }
                                } else null,
                            )

                            val trimmedQuery = countryQuery.trim()
                            val filteredCountries = remember(sortedCountries, trimmedQuery, europeLabel, otherLabel) {
                                if (trimmedQuery.isEmpty()) {
                                    sortedCountries
                                } else {
                                    sortedCountries.filter {
                                        ServerListHelpers.matchesCountrySearch(it, trimmedQuery, europeLabel, otherLabel)
                                    }
                                }
                            }

                            if (trimmedQuery.isEmpty()) {
                                // Clear country selection ("All countries")
                                DropdownMenuItem(
                                    modifier = Modifier.testTag("servers-country-all"),
                                    text = {
                                        Text(
                                            m.strings.get(R.string.servers_filter_countries_all),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (activeCountries.isEmpty()) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (activeCountries.isEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        )
                                    },
                                    trailingIcon = if (activeCountries.isEmpty()) {
                                        { Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) }
                                    } else null,
                                    onClick = {
                                        onClearCountries()
                                        countryMenuOpen = false
                                        countryQuery = ""
                                    },
                                )
                            }

                            // Country list sort switcher (By count / A-Z / By ping) in a compact SegmentedTrack
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 4.dp)
                                    .testTag("country-sort-bar"),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Rounded.SwapVert,
                                    null,
                                    Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                SegmentedTrack(Modifier.weight(1f)) {
                                    CountryFilterSort.entries.forEach { option ->
                                        SegmentedTrackItem(
                                            label = m.strings.get(option.labelRes),
                                            selected = countrySort == option,
                                            modifier = Modifier.testTag("country-sort-${option.name.lowercase()}"),
                                            horizontalPadding = 6.dp,
                                            verticalPadding = 4.dp,
                                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                            selectedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                            onClick = { onCountrySortChange(option) },
                                        )
                                    }
                                }
                            }

                            val semantic = LocalSemanticColors.current
                            val countryListScroll = rememberScrollState()
                            val pinnedSelected = remember(filteredCountries, activeCountries, trimmedQuery) {
                                if (trimmedQuery.isEmpty() && activeCountries.isNotEmpty()) {
                                    filteredCountries.filter { it.code != null && it.code in activeCountries }
                                } else {
                                    emptyList()
                                }
                            }
                            val remainingCountries = remember(filteredCountries, pinnedSelected) {
                                if (pinnedSelected.isEmpty()) {
                                    filteredCountries
                                } else {
                                    val pinnedCodes = pinnedSelected.mapNotNullTo(HashSet()) { it.code }
                                    filteredCountries.filter { it.code !in pinnedCodes }
                                }
                            }

                            if (filteredCountries.isEmpty()) {
                                Text(
                                    m.strings.get(R.string.servers_filter_country_not_found, trimmedQuery),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp)
                                        .testTag("country-filter-empty"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 250.dp)
                                        .verticalScroll(countryListScroll),
                                ) {
                                    if (pinnedSelected.isNotEmpty()) {
                                        val sectionLabel = m.strings.get(
                                            if (settings.serverFilterCountryMode == CountryFilterMode.Exclude) {
                                                R.string.servers_filter_excluded_section
                                            } else {
                                                R.string.servers_filter_selected_section
                                            },
                                        )
                                        Text(
                                            sectionLabel,
                                            modifier = Modifier
                                                .padding(horizontal = 12.dp, vertical = 2.dp)
                                                .testTag("country-filter-selected-section"),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        pinnedSelected.forEach { bucket ->
                                            CountryBucketMenuItem(
                                                bucket = bucket,
                                                bestLatencyLabel = bucket.bestLatencyMs?.let {
                                                    m.strings.get(R.string.servers_latency_value, it)
                                                },
                                                chosen = true,
                                                semantic = semantic,
                                                onToggleCountry = onToggleCountry,
                                            )
                                        }
                                        if (remainingCountries.isNotEmpty()) {
                                            HorizontalDivider(
                                                Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                                            )
                                        }
                                    }
                                    remainingCountries.forEach { bucket ->
                                        val code = bucket.code ?: return@forEach
                                        CountryBucketMenuItem(
                                            bucket = bucket,
                                            bestLatencyLabel = bucket.bestLatencyMs?.let {
                                                m.strings.get(R.string.servers_latency_value, it)
                                            },
                                            chosen = code in activeCountries,
                                            semantic = semantic,
                                            onToggleCountry = onToggleCountry,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3. Subscription / source filter dropdown (only when >1 source exists)
            if (showSources) {
                val sourceIndex = if (showCountries) 2 else 1
                Box {
                    DropdownTriggerButton(
                        label = selectedSource?.title ?: m.strings.get(R.string.servers_sources_label),
                        selected = sourceFilter != null,
                        leadingIcon = Icons.Rounded.Cloud,
                        emojiText = selectedSource != null,
                        shape = connectedSegmentShape(sourceIndex, dropdownCount, outer = 10.dp, inner = 4.dp),
                        modifier = Modifier.testTag("servers-source-filter"),
                        onClick = { sourceMenuOpen = true },
                    )
                    DropdownMenu(
                        expanded = sourceMenuOpen,
                        onDismissRequest = { sourceMenuOpen = false },
                        modifier = Modifier.widthIn(min = 220.dp, max = 300.dp),
                        shape = RoundedCornerShape(18.dp),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        DropdownMenuItem(
                            modifier = Modifier.testTag("servers-source-all"),
                            text = {
                                Text(
                                    m.strings.get(R.string.servers_sources_all),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (sourceFilter == null) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (sourceFilter == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                )
                            },
                            trailingIcon = if (sourceFilter == null) {
                                { Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) }
                            } else null,
                            onClick = {
                                sourceMenuOpen = false
                                onSourceFilterChange(null)
                            },
                        )
                        availableSources.forEach { bucket ->
                            val chosen = sourceFilter == bucket.filterKey
                            DropdownMenuItem(
                                modifier = Modifier.testTag("servers-source-${bucket.filterKey}"),
                                text = {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            rememberEmojiText(bucket.title, 13.sp),
                                            Modifier.weight(1f),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            bucket.count.toString(),
                                            style = MonoStyle.copy(fontSize = 11.sp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                                onClick = {
                                    sourceMenuOpen = false
                                    onSourceFilterChange(bucket.filterKey)
                                },
                            )
                        }
                    }
                }
            }
        }

        // Micro-divider separating dropdown controls from toggle M3 Filter Chips
        if (hasToggleChips) {
            Box(
                Modifier
                    .padding(horizontal = 2.dp)
                    .width(1.dp)
                    .height(18.dp)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)),
            )
        }

        // 4. Auto / Failover groups M3 Filter Chip (8dp rounded-rect, Check when active)
        if (autoCount > 0) {
            M3FilterChip(
                label = "${m.strings.get(R.string.servers_filter_auto)} · $autoCount",
                selected = autoOnly,
                leadingIcon = Icons.Rounded.AutoAwesome,
                modifier = Modifier.testTag("servers-filter-auto"),
                onClick = onToggleAutoOnly,
            )
        }

        // 5. Multi-select Protocol M3 Filter Chips (8dp rounded-rect, Check when active)
        if (availableProtocols.size > 1) {
            availableProtocols.forEach { proto ->
                M3FilterChip(
                    label = proto.label,
                    selected = proto in activeProtocols,
                    modifier = Modifier.testTag("filter-protocol-${proto.name}"),
                    onClick = { onToggleProtocol(proto) },
                )
            }
        }

        // 6. Quiet borderless TextButton reset control (only when any filter/sort is active)
        if (hasActiveFilter) {
            ResetFiltersTextButton(
                label = m.strings.get(R.string.servers_filter_clear),
                modifier = Modifier.testTag("clear-server-filters"),
                onClick = onClearFilters,
            )
        }
    }
}

@Composable
private fun CountryBucketMenuItem(
    bucket: CountryBucket,
    bestLatencyLabel: String?,
    chosen: Boolean,
    semantic: MyDropSemanticColors,
    onToggleCountry: (String) -> Unit,
) {
    val code = bucket.code ?: return
    val line = if (bucket.flag.isNotEmpty()) "${bucket.flag} ${bucket.displayName}" else bucket.displayName
    DropdownMenuItem(
        modifier = Modifier.testTag("filter-country-$code"),
        text = {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    rememberEmojiText(line, 14.sp),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (bucket.bestLatencyMs != null && bestLatencyLabel != null) {
                    Text(
                        bestLatencyLabel,
                        style = MonoStyle.copy(fontSize = 11.sp),
                        color = latencyColor(bucket.bestLatencyMs, semantic),
                    )
                }
                Text(
                    bucket.count.toString(),
                    style = MonoStyle.copy(fontSize = 11.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (chosen) {
                    Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
        },
        onClick = { onToggleCountry(code) },
    )
}

@Composable
private fun ResetFiltersTextButton(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val light = isLightTheme()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        if (hovered) scheme.onSurface.copy(alpha = if (light) 0.06f else 0.09f) else Color.Transparent,
        colorTween(),
        label = "reset-filters-bg",
    )

    Row(
        modifier
            .defaultMinSize(minHeight = 32.dp)
            .pressMorph(interaction)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .hoverable(interaction)
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(Icons.Rounded.FilterAltOff, null, Modifier.size(14.dp), tint = scheme.primary)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = scheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
