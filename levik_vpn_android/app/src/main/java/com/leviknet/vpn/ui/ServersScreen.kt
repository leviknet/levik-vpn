package com.leviknet.vpn.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leviknet.vpn.R
import com.leviknet.vpn.core.network.LevikStatusSnapshot
import com.leviknet.vpn.core.network.TrafficSummary
import com.leviknet.vpn.ui.theme.LevikBlue
import com.leviknet.vpn.vpn.CountryServerGroup
import com.leviknet.vpn.vpn.CountryServerNode
import com.leviknet.vpn.vpn.EXTERNAL_AUTO_ID
import com.leviknet.vpn.vpn.PreparedTunnelProfile
import com.leviknet.vpn.vpn.ServerProtocolGroup
import com.leviknet.vpn.vpn.TunnelEngineKind
import com.leviknet.vpn.vpn.TunnelServer
import com.leviknet.vpn.vpn.TunnelServerCategory
import com.leviknet.vpn.vpn.VpnConnectionState
import com.leviknet.vpn.vpn.VpnSnapshot
import com.leviknet.vpn.vpn.groupByCountry
import com.leviknet.vpn.vpn.hasUnlimitedTraffic
import com.leviknet.vpn.vpn.isMobileServer
import com.leviknet.vpn.vpn.localizedCountryName
import com.leviknet.vpn.vpn.localizedName
import com.leviknet.vpn.vpn.protocol
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.serialization.json.JsonObject

private data class ServerSelection(
    val vpn: VpnSnapshot,
    val selectedId: String?,
    val automatic: Boolean,
    val advanced: Boolean,
    val pings: Map<String, Long?>,
    val pinging: Boolean,
    val maintenance: Map<String, Long>,
    val load: Map<String, Double>,
    val favorites: Set<String>,
    val toggleFavorite: (String) -> Unit,
) {
    fun selected(server: TunnelServer) = !automatic && server.id == selectedId
    fun active(node: CountryServerNode) = node.group.active(selectedId)
}

@Composable
internal fun ServersScreen(
    modifier: Modifier,
    mobileTraffic: TrafficSummary?,
    profile: PreparedTunnelProfile?,
    advancedMode: Boolean,
    selectedServerId: String?,
    vpn: VpnSnapshot,
    onReconnectAll: () -> Unit,
    loading: Boolean,
    selectingAutomatic: Boolean,
    canRefresh: Boolean,
    onRefresh: () -> Unit,
    onServerSelected: (String) -> Unit,
    onCountrySelected: (String) -> Unit,
    onYandexSetup: (Boolean) -> Unit,
    yandexAvailable: Boolean,
    automaticServer: Boolean,
    onAutomaticServer: () -> Unit,
    serverPings: Map<String, Long?>,
    serverMaintenance: Map<String, Long>,
    serverLoad: Map<String, Double>,
    pingingServers: Boolean,
    favoriteServerIds: Set<String>,
    onToggleFavorite: (String) -> Unit,
    searchQuery: String,
    onSearchQueryChanged: (String) -> Unit,
    filterType: ServerFilterType,
    onFilterChanged: (ServerFilterType) -> Unit,
    levikStatus: LevikStatusSnapshot? = null,
) {
    val yandexName = stringResource(R.string.yandex_title)
    // Keep the setup shortcut local until the encrypted profile has a real entry.
    val servers = remember(profile, yandexAvailable, yandexName) {
        val existing = profile?.servers.orEmpty()
        if (yandexAvailable && existing.none { it.engine == TunnelEngineKind.LEVIK_YANDEX }) {
            existing + TunnelServer(
                id = "yandex:document", tag = "yandex:document", name = yandexName,
                countryCode = "XX", outbound = JsonObject(emptyMap()),
                engine = TunnelEngineKind.LEVIK_YANDEX,
                category = TunnelServerCategory.MOBILE_ALLOWLIST,
            )
        } else existing
    }
    val selection = ServerSelection(
        vpn, selectedServerId, automaticServer, advancedMode, serverPings, pingingServers,
        serverMaintenance, serverLoad, favoriteServerIds, onToggleFavorite,
    )
    val resources = LocalResources.current
    val locale = LocalConfiguration.current.locales[0]
    val query = searchQuery.trim()
    val mobileLabel = stringResource(R.string.filter_mobile_allowlist)
    val sortBySpeed = filterType == ServerFilterType.FASTEST
    // Keep the same node numbers and protocol variants across sorting, search and favorites.
    val allCountries = remember(servers) { groupByCountry(servers.filterNot(TunnelServer::isMobileServer)) }
    val (countries, mobile) = remember(
        allCountries, servers, locale, filterType, query, favoriteServerIds,
        if (sortBySpeed) serverPings else null, if (sortBySpeed) selectedServerId else null,
    ) {
        fun matches(server: TunnelServer) =
            filterType.matches(server, favoriteServerIds) && (
                query.isEmpty() || server.localizedName(resources).contains(query, ignoreCase = true) ||
                    server.countryCode.contains(query, ignoreCase = true) ||
                    (server.isMobileServer() && mobileLabel.contains(query, ignoreCase = true)) ||
                    localizedCountryName(server.countryCode, locale)?.contains(query, ignoreCase = true) == true
                )
        fun latency(node: CountryServerNode) = serverPings[selection.active(node).id] ?: Long.MAX_VALUE
        val groups = allCountries.mapNotNull { country ->
            val nodes = country.nodes.filter { it.group.variants.any(::matches) }
            if (nodes.isEmpty()) null else country.copy(nodes = if (sortBySpeed) nodes.sortedBy(::latency) else nodes)
        }
        val allowlist = servers.filter { it.isMobileServer() && matches(it) }
        if (sortBySpeed) {
            groups.sortedBy { latency(it.nodes.first()) } to allowlist.sortedBy { serverPings[it.id] ?: Long.MAX_VALUE }
        } else groups to allowlist
    }
    val list = rememberLazyListState()
    val focus = LocalFocusManager.current
    var openCountry by rememberSaveable(profile?.subscriptionId) { mutableStateOf<String?>(null) }
    val initialLoading = showInitialServerLoading(loading, !profile?.servers.isNullOrEmpty())
    val mobileShortcut = filterType == ServerFilterType.ALL && query.isEmpty() && countries.isNotEmpty()
    val incidents = levikStatus?.servers?.count { it.state != "online" } ?: 0
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        state = list,
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp),
    ) {
        item(key = "tools") {
            LevikHeader(stringResource(R.string.nav_servers)) {
                val description = stringResource(R.string.servers_refresh)
                IconButton(
                    onClick = onRefresh,
                    enabled = canRefresh && !loading,
                    modifier = Modifier.semantics { contentDescription = description },
                ) {
                    if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Icon(painterResource(R.drawable.lv_refresh_cw), null, Modifier.size(22.dp))
                }
            }
            ServerSearch(searchQuery, onSearchQueryChanged)
            Spacer(Modifier.height(12.dp))
            ServerFilters(filterType) { type ->
                focus.clearFocus()
                onFilterChanged(type)
            }
            if (loading && !initialLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
            HotSwitchNotice(vpn, onReconnectAll, Modifier.padding(vertical = 8.dp))
            if (levikStatus != null && incidents > 0) ServerHealth(levikStatus, incidents)
            if (!initialLoading && servers.isNotEmpty() && query.isEmpty() &&
                (filterType == ServerFilterType.ALL || sortBySpeed)
            ) {
                Spacer(Modifier.height(16.dp))
                SmartAutoCard(automaticServer, smartAutoUiStatus(vpn, selectingAutomatic), onAutomaticServer)
            }
        }
        when {
            initialLoading -> item {
                Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            countries.isEmpty() && mobile.isEmpty() -> item {
                Text(
                    text = stringResource(when {
                        servers.isEmpty() -> R.string.servers_empty
                        query.isNotEmpty() -> R.string.catalog_no_matches
                        filterType == ServerFilterType.FAVORITES -> R.string.catalog_no_favorites
                        else -> R.string.catalog_no_matches
                    }),
                    modifier = Modifier.fillMaxWidth().padding(28.dp),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> {
                if (countries.isNotEmpty()) {
                    item(key = "country_header") {
                        val title = when (filterType) {
                            ServerFilterType.FASTEST -> R.string.catalog_by_speed
                            ServerFilterType.FAVORITES -> R.string.catalog_favorites
                            else -> R.string.catalog_countries
                        }
                        SectionLabel(stringResource(title), countries.size)
                    }
                    itemsIndexed(countries, key = { _, country -> "country/${country.id}" }) { index, country ->
                        if (index > 0) HorizontalDivider(Modifier.padding(start = 50.dp, end = 6.dp))
                        val code = country.countryCode
                        if (code != null && localizedCountryName(code, locale) != null) {
                            CountryRow(country, selection, onToggleFavorite) {
                                focus.clearFocus()
                                openCountry = country.id
                            }
                        } else {
                            ServerChoice(
                                group = country.nodes.first().group,
                                selection = selection,
                                onSelect = onServerSelected,
                                onYandexSetup = onYandexSetup.takeIf { yandexAvailable },
                            )
                        }
                    }
                }
                if (mobile.isNotEmpty() && mobileShortcut) {
                    item(key = "mobile_link") {
                        Spacer(Modifier.height(16.dp))
                        LevikGroup {
                            LevikRow(
                                icon = R.drawable.lv_radio_tower,
                                title = stringResource(R.string.filter_mobile_allowlist),
                                onClick = { onFilterChanged(ServerFilterType.MOBILE_ALLOWLIST) },
                                value = mobileTraffic?.takeIf { it.limitBytes > 0 && mobile.any { server -> !server.hasUnlimitedTraffic() } }
                                    ?.let { formatBytes(it.remainingBytes()) },
                            )
                        }
                    }
                } else if (mobile.isNotEmpty()) {
                    val (unlimited, metered) = mobile.partition(TunnelServer::hasUnlimitedTraffic)
                    item(key = "mobile_header") {
                        MobileHeader(mobileTraffic, metered.isNotEmpty())
                    }
                    listOf(metered, unlimited).forEachIndexed { index, group ->
                        if (group.isEmpty()) return@forEachIndexed
                        item(key = "allowance/$index") {
                            SectionLabel(stringResource(when {
                                index == 1 -> R.string.servers_traffic_unlimited
                                unlimited.isNotEmpty() -> R.string.servers_traffic_limited
                                else -> R.string.catalog_mobile_network
                            }))
                            if (index == 1) SecondaryLine(stringResource(R.string.servers_traffic_unlimited_desc))
                        }
                        items(group, key = { "mobile/${it.id}" }) { server ->
                            ServerChoice(
                                group = ServerProtocolGroup(listOf(server)),
                                selection = selection,
                                onSelect = onServerSelected,
                                onYandexSetup = onYandexSetup.takeIf { yandexAvailable },
                            )
                        }
                    }
                    item(key = "availability") {
                        SecondaryLine(stringResource(R.string.catalog_availability), Modifier.padding(top = 18.dp))
                    }
                }
            }
        }
        item(key = "catalog_notes") {
            if (vpn.state == VpnConnectionState.CONNECTED) {
                SecondaryLine(stringResource(R.string.hot_switch_explainer), Modifier.padding(top = 14.dp))
            }
            if (levikStatus != null && incidents == 0) ServerHealth(levikStatus, incidents)
        }
    }
    LaunchedEffect(filterType, query) {
        if (list.firstVisibleItemIndex > 0) list.scrollToItem(0)
    }
    val country = countries.firstOrNull { it.id == openCountry }
    if (country != null) {
        val code = country.countryCode ?: return
        val dismiss = { openCountry = null }
        LevikSheet(onDismiss = dismiss) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CountryFlag(code)
                Spacer(Modifier.width(12.dp))
                Text(
                    localizedCountryName(code, locale) ?: code,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(12.dp))
            SecondaryLine(stringResource(R.string.catalog_select_server))
            Spacer(Modifier.height(18.dp))
            country.nodes.forEachIndexed { index, node ->
                if (index != 0) HorizontalDivider(Modifier.padding(horizontal = 4.dp))
                ServerChoice(
                    group = node.group,
                    title = node.label ?: stringResource(R.string.server_number, node.number),
                    selection = selection,
                    onSelect = { dismiss(); onServerSelected(it) },
                )
            }
            Spacer(Modifier.height(18.dp))
            Surface(
                onClick = { dismiss(); onCountrySelected(code) },
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(R.string.catalog_select_best),
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(vertical = 16.dp, horizontal = 12.dp),
                )
            }
        }
    } else if (openCountry != null && !loading) {
        LaunchedEffect(openCountry) { openCountry = null }
    }
}

@Composable
private fun ServerSearch(query: String, onChange: (String) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val focus = LocalFocusManager.current
    val label = stringResource(R.string.catalog_search)
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(17.dp)
    BasicTextField(
        value = query,
        onValueChange = onChange,
        interactionSource = interaction,
        modifier = Modifier.fillMaxWidth().clip(shape).background(colors.surfaceVariant)
            .border(1.dp, if (focused) colors.primary else Color.Transparent, shape)
            .semantics { contentDescription = label },
        singleLine = true,
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface, fontSize = 15.sp),
        decorationBox = { input ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(start = 15.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.lv_search), null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f).padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text(label, color = colors.onSurfaceVariant, fontSize = 15.sp)
                    input()
                }
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onChange("") }) {
                        Icon(painterResource(R.drawable.lv_x), stringResource(R.string.catalog_clear), Modifier.size(20.dp))
                    }
                }
            }
        },
    )
}

@Composable
private fun ServerFilters(current: ServerFilterType, onChange: (ServerFilterType) -> Unit) {
    val options = listOf(
        ServerFilterType.ALL to R.string.filter_all,
        ServerFilterType.FASTEST to R.string.filter_fastest,
        ServerFilterType.FAVORITES to R.string.filter_favorites,
        ServerFilterType.MOBILE_ALLOWLIST to R.string.filter_mobile_allowlist,
        ServerFilterType.REGULAR to R.string.filter_regular,
    )
    val scroll = rememberScrollState()
    LaunchedEffect(current) {
        if (current == ServerFilterType.MOBILE_ALLOWLIST || current == ServerFilterType.REGULAR) {
            scroll.animateScrollTo(scroll.maxValue)
        }
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(scroll).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        options.forEach { (type, label) ->
            ChoicePill(stringResource(label), type == current, onClick = { onChange(type) })
        }
    }
}

@Composable
private fun ChoicePill(label: String, active: Boolean, hint: String? = null, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier.heightIn(min = 48.dp).clip(CircleShape)
            .selectable(selected = active, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.clip(CircleShape).background(if (active) LevikBlue else colors.surface)
                .padding(horizontal = 13.dp, vertical = 9.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val tint = if (active) Color.White else colors.onSurfaceVariant
            Text(label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp, color = tint)
            if (hint != null) Text(hint, fontSize = 12.sp, lineHeight = 16.sp, color = tint)
        }
    }
}

@Composable
private fun SmartAutoCard(active: Boolean, status: SmartAutoUiStatus, onSelect: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val shape = RoundedCornerShape(22.dp)
    val background = when {
        !active -> listOf(colors.surface, colors.surface)
        dark -> listOf(Color(0xFF1F4082), Color(0xFF142C56), Color(0xFF0D1E37))
        else -> listOf(Color(0xFFDCEBFF), Color(0xFFEEF6FF))
    }
    Row(
        Modifier.fillMaxWidth().clip(shape).background(Brush.horizontalGradient(background))
            .border(1.dp, if (active) colors.primary.copy(alpha = 0.48f) else colors.outlineVariant, shape)
            .selectable(selected = active, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 18.dp, vertical = 17.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(15.dp),
    ) {
        Box(
            Modifier.size(44.dp).clip(RoundedCornerShape(15.dp))
                .background(Brush.linearGradient(listOf(Color(0xFF65C8FF), Color(0xFF1460FF), Color(0xFF194EF4)))),
            contentAlignment = Alignment.Center,
        ) { Icon(painterResource(R.drawable.lv_wand_sparkles), null, Modifier.size(24.dp), tint = Color.White) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stringResource(R.string.catalog_smart_auto), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(
                stringResource(if (!active) R.string.catalog_auto_summary else when (status) {
                    SmartAutoUiStatus.READY -> R.string.catalog_auto_summary
                    SmartAutoUiStatus.PREPARING -> R.string.smart_auto_preparing
                    SmartAutoUiStatus.CONNECTING -> R.string.smart_auto_connecting
                    SmartAutoUiStatus.CONNECTED -> R.string.catalog_auto_live
                    SmartAutoUiStatus.RECOVERING -> R.string.smart_auto_recovering
                    SmartAutoUiStatus.PAUSED -> R.string.smart_auto_paused
                }),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = if (active && dark) Color(0xFFB3CAEB) else colors.onSurfaceVariant,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
        }
        ChoiceMark(active)
    }
}

@Composable
private fun ChoiceMark(active: Boolean) {
    Box(
        modifier = Modifier.size(22.dp).clip(CircleShape).background(if (active) LevikBlue else Color.Transparent)
            .border(1.5.dp, if (active) LevikBlue else MaterialTheme.colorScheme.outline, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (active) Icon(painterResource(R.drawable.lv_check), null, Modifier.size(16.dp), tint = Color.White)
    }
}

@Composable
private fun ServerHealth(status: LevikStatusSnapshot, incidents: Int) {
    val tint = if (incidents > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painterResource(if (incidents > 0) R.drawable.lv_info else R.drawable.lv_shield_check),
            null, Modifier.size(20.dp), tint = tint,
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                if (incidents > 0) stringResource(R.string.levik_status_incidents, incidents)
                else stringResource(R.string.levik_status_operational),
                color = tint, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
            )
            SecondaryLine(stringResource(R.string.levik_status_servers, status.servers.size - incidents, status.servers.size))
        }
    }
}

@Composable
private fun SecondaryLine(value: String, modifier: Modifier = Modifier) {
    Text(
        value, modifier, style = MaterialTheme.typography.bodySmall, fontSize = 13.sp, lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SectionLabel(label: String, count: Int? = null) {
    FlowRow(
        Modifier.padding(start = 3.dp, top = 21.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        if (count != null) Text(count.toString(), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MobileHeader(traffic: TrafficSummary?, metered: Boolean) {
    Row(Modifier.padding(top = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        ServerIcon(R.drawable.lv_radio_tower, large = true)
        Spacer(Modifier.width(12.dp))
        Column {
            Text(stringResource(R.string.filter_mobile_allowlist), fontWeight = FontWeight.Bold, fontSize = 19.sp)
            SecondaryLine(stringResource(R.string.catalog_mobile_description))
        }
    }
    if (metered) {
        Spacer(Modifier.height(20.dp))
        LevikGroup {
            Column(Modifier.fillMaxWidth().padding(19.dp)) {
                when {
                    traffic == null -> SecondaryLine(stringResource(R.string.servers_traffic_unknown))
                    traffic.limitBytes <= 0L -> SecondaryLine(stringResource(R.string.servers_traffic_no_limit))
                    else -> {
                        val left = traffic.remainingBytes()
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                stringResource(R.string.catalog_remaining, formatBytes(left)),
                                fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                            Text(
                                stringResource(R.string.catalog_allowance, formatBytes(traffic.limitBytes)),
                                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        UsageMeter(left.toFloat() / traffic.limitBytes, Modifier.height(7.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerIcon(@DrawableRes icon: Int, large: Boolean = false) {
    val color = MaterialTheme.colorScheme.primary
    Box(
        Modifier.size(if (large) 48.dp else 35.dp).clip(RoundedCornerShape(if (large) 17.dp else 12.dp))
            .background(color.copy(alpha = 0.12f)),
        contentAlignment = Alignment.Center,
    ) { Icon(painterResource(icon), null, Modifier.size(if (large) 22.dp else 19.dp), tint = color) }
}

@Composable
private fun CountryRow(
    country: CountryServerGroup,
    selection: ServerSelection,
    onToggleFavorite: (String) -> Unit,
    onOpen: () -> Unit,
) {
    val code = country.countryCode
    val title = localizedCountryName(code, LocalConfiguration.current.locales[0]) ?: return
    val selectedNode = country.nodes.firstOrNull { selection.selected(selection.active(it)) }
    val isSelected = selectedNode != null
    val variants = country.nodes.flatMap { it.group.variants }
    val favorites = variants.filter { it.id in selection.favorites }
    val ping = if (selectedNode != null) selection.pings[selection.active(selectedNode).id]
    else country.nodes.mapNotNull { selection.pings[selection.active(it).id] }.minOrNull()
    val subtitle = listOfNotNull(
        pluralStringResource(R.plurals.server_country_count, country.nodes.size, country.nodes.size),
        selectedNode?.let { it.label ?: stringResource(R.string.server_number, it.number) },
        switchHint(countrySwitchHint(selection.vpn, variants.map(TunnelServer::id))),
    ).joinToString(" · ")
    val hint = stringResource(R.string.server_country_servers, title)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(17.dp)).background(selectionColor(isSelected))
            .heightIn(min = 66.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).clip(RoundedCornerShape(17.dp))
                .semantics { selected = isSelected }
                .clickable(onClickLabel = hint, role = Role.Button, onClick = onOpen)
                .heightIn(min = 66.dp).padding(start = 3.dp, end = 5.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CountryFlag(code, Modifier.size(34.dp))
            Spacer(Modifier.width(14.dp))
            ServerLabel(title, subtitle, ping, selection.pinging, Modifier.weight(1f))
        }
        FavoriteButton(favorites.isNotEmpty(), title) {
            // Favorites are server IDs, never synthetic country IDs. Keep independently
            // starred nodes intact if several were chosen in a single country.
            when (favorites.size) {
                0 -> onToggleFavorite(selection.active(selectedNode ?: country.nodes.first()).id)
                1 -> onToggleFavorite(favorites.single().id)
                else -> onOpen()
            }
        }
    }
}

@Composable
private fun selectionColor(selected: Boolean): Color =
    if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent

@Composable
private fun FavoriteButton(favorite: Boolean, title: String, onToggle: () -> Unit) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    IconButton(onClick = onToggle) {
        val label = stringResource(if (favorite) R.string.favorite_remove else R.string.favorite_toggle)
        Icon(
            painterResource(if (favorite) R.drawable.ic_star_filled else R.drawable.lv_star),
            "$label, $title", Modifier.size(21.dp),
            tint = when {
                !favorite -> MaterialTheme.colorScheme.onSurfaceVariant
                dark -> Color(0xFFFFBF65)
                else -> Color(0xFFC97400)
            },
        )
    }
}

@Composable
private fun ServerLabel(
    title: String,
    subtitle: String,
    ping: Long?,
    pinging: Boolean,
    modifier: Modifier,
    showPing: Boolean = true,
) {
    BoxWithConstraints(modifier) {
        val compact = LocalDensity.current.fontScale > 1.15f || maxWidth < 212.dp
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
                if (subtitle.isNotBlank()) SecondaryLine(subtitle)
                if (showPing && compact) ServerLatency(ping, pinging)
            }
            if (showPing && !compact) {
                Spacer(Modifier.width(6.dp))
                ServerLatency(ping, pinging)
            }
        }
    }
}

@Composable
private fun ServerLatency(ping: Long?, pinging: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SignalBarsIndicator(ping)
        Spacer(Modifier.width(7.dp))
        Text(
            text = when {
                ping != null -> stringResource(R.string.ping_ms, ping.toInt())
                pinging -> stringResource(R.string.server_ping_checking_short)
                else -> stringResource(R.string.not_available)
            },
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun switchHint(hint: ServerSwitchHint?): String? = when (hint) {
    ServerSwitchHint.HOT_SWITCH -> stringResource(R.string.hot_switch_label)
    ServerSwitchHint.RECONNECT -> stringResource(R.string.server_switch_reconnect)
    ServerSwitchHint.MAY_RECONNECT -> stringResource(R.string.server_switch_may_reconnect)
    null -> null
}

private val maintenanceTime = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)

@Composable
private fun ServerChoice(
    group: ServerProtocolGroup,
    selection: ServerSelection,
    onSelect: (String) -> Unit,
    title: String? = null,
    onYandexSetup: ((Boolean) -> Unit)? = null,
) {
    val server = group.active(selection.selectedId)
    val favoriteIds = group.variants.map(TunnelServer::id).filter(selection.favorites::contains)
    val selected = selection.selected(server)
    val mobile = server.isMobileServer()
    val external = server.id == EXTERNAL_AUTO_ID
    val yandex = server.engine == TunnelEngineKind.LEVIK_YANDEX
    val name = title ?: server.localizedName(LocalResources.current).removePrefix("🚀").trimStart()
        .ifEmpty { server.localizedName(LocalResources.current) }
    val maintenance = selection.maintenance[server.id]
    val load = selection.load[server.id]
    val subtitle = listOfNotNull(
        when {
            external -> stringResource(R.string.external_pool_description)
            maintenance != null -> stringResource(
                R.string.server_maintenance_until,
                maintenanceTime.format(Instant.ofEpochMilli(maintenance).atZone(ZoneId.systemDefault())),
            )
            load != null -> stringResource(when {
                load < 0.4 -> R.string.server_load_free
                load < 0.75 -> R.string.server_load_busy
                else -> R.string.server_load_full
            })
            mobile && server.hasUnlimitedTraffic() -> stringResource(R.string.servers_traffic_unlimited_label)
            else -> null
        },
        switchHint(serverSwitchHint(selection.vpn, server.id)),
    ).joinToString(" · ")
    Column(Modifier.fillMaxWidth().padding(vertical = if (mobile) 3.dp else 0.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .background(selectionColor(selected && title == null))
                .selectable(selected = selected, role = Role.RadioButton, onClick = { onSelect(server.id) })
                .heightIn(min = 68.dp).padding(start = if (title == null) 12.dp else 4.dp, end = 10.dp)
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (title == null) {
                when {
                    yandex -> ServerIcon(R.drawable.lv_globe)
                    mobile -> ServerIcon(R.drawable.lv_antenna)
                    else -> CountryFlag(server.countryCode)
                }
                Spacer(Modifier.width(12.dp))
            }
            ServerLabel(
                name, subtitle, selection.pings[server.id], selection.pinging, Modifier.weight(1f), showPing = !external,
            )
            if (!external) {
                FavoriteButton(favoriteIds.isNotEmpty(), name) {
                    if (favoriteIds.isEmpty()) selection.toggleFavorite(server.id)
                    else favoriteIds.forEach(selection.toggleFavorite)
                }
            } else Spacer(Modifier.width(12.dp))
            ChoiceMark(selected)
        }
        if ((selection.advanced || group.variants.any { it.engine == TunnelEngineKind.LEVIK_TSUBASA }) && group.variants.size > 1) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                group.variants.forEach { variant ->
                    ChoicePill(
                        variant.protocol().label,
                        variant.id == server.id,
                        switchHint(serverSwitchHint(selection.vpn, variant.id)),
                    ) { onSelect(variant.id) }
                }
            }
        }
        if (server.engine == TunnelEngineKind.LEVIK_RELAY) {
            var showGuide by remember(server.id) { mutableStateOf(false) }
            if (showGuide) RelayConnectionGuideDialog(onDismiss = { showGuide = false })
            TextButton(onClick = { showGuide = true }) {
                Icon(painterResource(R.drawable.lv_info), null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.relay_guide_open))
            }
        }
        if (yandex && onYandexSetup != null) {
            val telemost = server.id == "yandex:telemost"
            FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoicePill(stringResource(R.string.yandex_documents), !telemost) { onSelect("yandex:document") }
                ChoicePill(stringResource(R.string.yandex_telemost), telemost) { onSelect("yandex:telemost") }
            }
            TextButton(onClick = { onYandexSetup(telemost) }) { Text(stringResource(R.string.yandex_manage_link)) }
        }
    }
}
