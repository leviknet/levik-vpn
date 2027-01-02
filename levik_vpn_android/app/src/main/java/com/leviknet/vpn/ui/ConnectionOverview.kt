package com.leviknet.vpn.ui

import android.text.format.DateFormat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leviknet.vpn.R
import com.leviknet.vpn.ui.theme.levikLayout
import com.leviknet.vpn.vpn.*
import kotlinx.coroutines.flow.StateFlow
import java.util.Date
import java.util.Locale

@Composable
internal fun ConnectionOverview(
    state: AppUiState,
    modifier: Modifier,
    onSettings: () -> Unit,
    onDrop: (() -> Unit)?,
    onConnect: () -> Unit,
    onResume: () -> Unit,
    onPause: () -> Unit,
    onServers: () -> Unit,
    onMode: () -> Unit,
    onStats: () -> Unit,
    notices: @Composable ColumnScope.() -> Unit = {},
    details: @Composable ColumnScope.() -> Unit = {},
    trafficMetrics: StateFlow<VpnTrafficMetrics>? = null,
) {
    val colors = MaterialTheme.colorScheme
    val vpn = state.vpn
    val connected = vpn.state == VpnConnectionState.CONNECTED
    val paused = vpn.state == VpnConnectionState.PAUSED
    val toggle = if (paused) onResume else onConnect
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier.fillMaxSize()) {
        val twoPane = maxWidth >= 580.dp && maxHeight < 485.dp
        val showBrand = (if (twoPane) maxWidth * .5f else maxWidth) > 252.dp * scale
        val layout = levikLayout(maxWidth, maxHeight, scale)
        val header: @Composable () -> Unit = {
            Row(
                Modifier.fillMaxWidth().padding(start = layout.inset, end = 10.dp).heightIn(min = 60.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(28.dp).scale(2.12f))
                if (showBrand) {
                    Text(
                        stringResource(R.string.app_name),
                        Modifier.weight(1f).padding(start = 10.dp),
                        fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.65).sp,
                        lineHeight = 28.sp,
                    )
                } else Spacer(Modifier.weight(1f))
                if (onDrop != null) {
                    IconButton(onClick = onDrop) {
                        Icon(painterResource(R.drawable.lv_send), stringResource(R.string.ui_transfer_files))
                    }
                }
                IconButton(onClick = onSettings) {
                    Icon(painterResource(R.drawable.lv_settings), stringResource(R.string.profile_settings))
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = layout.inset), content = notices)
        }
        val controls: @Composable () -> Unit = {
            Spacer(Modifier.height(layout.gap))
            ConnectionStatus(state, trafficMetrics, Modifier.padding(horizontal = layout.inset))
            ConnectionDial(
                state = vpn.state,
                onClick = toggle,
                statusOverride = vpn.connectionCheck()?.title?.let { stringResource(it) },
                enabled = vpn.state != VpnConnectionState.STOPPING,
                modifier = Modifier.fillMaxWidth().height(layout.dialHeight),
            )
            if (connected) {
                Surface(
                    onClick = onPause,
                    shape = MaterialTheme.shapes.extraLarge,
                    color = colors.surfaceContainerHigh,
                    contentColor = colors.onSurface,
                    modifier = Modifier.padding(horizontal = layout.inset),
                ) {
                    Row(
                        Modifier.heightIn(min = 44.dp).padding(horizontal = 18.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(painterResource(R.drawable.lv_pause), null, Modifier.size(16.dp))
                        Text(stringResource(R.string.ui_pause), style = MaterialTheme.typography.labelLarge)
                    }
                }
            } else {
                val label = when {
                    vpn.state == VpnConnectionState.STOPPING -> R.string.status_stopping
                    paused -> if (vpn.pausedAtHome == null) R.string.ui_resume else R.string.home_sleep_resume
                    vpn.state == VpnConnectionState.DISCONNECTED && !state.refreshing -> R.string.ui_connect
                    vpn.state == VpnConnectionState.ERROR -> R.string.ui_try_again
                    vpn.state == VpnConnectionState.LOCKDOWN -> R.string.ui_try_again
                    else -> R.string.drop_cancel
                }
                TextButton(onClick = toggle, enabled = vpn.state != VpnConnectionState.STOPPING) {
                    Text(stringResource(label), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                }
            }
        }
        val data: @Composable () -> Unit = {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = layout.inset)
                    .padding(top = layout.gap, bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                RouteOverview(state, onServers, onMode)
                if (vpn.state != VpnConnectionState.ERROR && vpn.state != VpnConnectionState.LOCKDOWN) {
                    SpeedOverview(state, trafficMetrics, onStats, Modifier.padding(top = layout.gap))
                }
                details()
            }
        }
        if (twoPane) {
            Row(Modifier.fillMaxSize()) {
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) { controls() }
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                    header()
                    data()
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                header()
                controls()
                data()
            }
        }
    }
}

@Composable
private fun ConnectionStatus(
    state: AppUiState,
    trafficMetrics: StateFlow<VpnTrafficMetrics>?,
    modifier: Modifier,
) {
    val vpn = state.vpn
    val check = if (vpn.state == VpnConnectionState.RECONNECTING && vpn.internetCheck == InternetCheck.OFFLINE) {
        InternetCheck.OFFLINE
    } else vpn.connectionCheck()
    val colors = MaterialTheme.colorScheme
    val connected = vpn.state == VpnConnectionState.CONNECTED
    val failed = vpn.state == VpnConnectionState.ERROR || vpn.state == VpnConnectionState.LOCKDOWN ||
        check == InternetCheck.BLOCKED || check == InternetCheck.OFFLINE
    val progress = vpn.externalPoolProgress
    val title = when {
        progress != null -> R.string.external_pool_checking
        check?.title != null -> check.title
        connected -> R.string.ui_on
        vpn.state == VpnConnectionState.PAUSED -> if (vpn.pausedAtHome == null) R.string.ui_paused else R.string.status_home
        vpn.state == VpnConnectionState.RECONNECTING -> R.string.status_reconnecting
        vpn.state == VpnConnectionState.STOPPING -> R.string.status_stopping
        vpn.state == VpnConnectionState.LOCKDOWN -> R.string.status_lockdown
        failed -> R.string.status_error
        state.refreshing || vpn.state == VpnConnectionState.CONNECTING -> R.string.ui_connecting
        state.trialReady -> R.string.trial_ready
        else -> R.string.ui_off
    }
    val duration = connected && check?.title == null && progress == null
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        ) {
            if (duration && check == InternetCheck.VERIFIED) {
                Icon(painterResource(R.drawable.lv_shield_check), null, Modifier.size(26.dp), colors.tertiary)
            }
            Text(
                stringResource(title ?: R.string.status_connected),
                color = if (failed) colors.error else colors.onBackground,
                style = if (check?.title != null || LocalDensity.current.fontScale > 1.15f) {
                    MaterialTheme.typography.headlineSmall
                } else MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )
        }
        ConnectionStatusCaption(
            state = state,
            trafficMetrics = trafficMetrics,
            duration = duration,
            failed = failed,
            check = check,
        )
        if (progress != null) ExternalPoolCheck(progress)
    }
}

@Composable
private fun ConnectionStatusCaption(
    state: AppUiState,
    trafficMetrics: StateFlow<VpnTrafficMetrics>?,
    duration: Boolean,
    failed: Boolean,
    check: InternetCheck?,
) {
    val vpn = state.vpn
    val progress = vpn.externalPoolProgress
    val connected = vpn.state == VpnConnectionState.CONNECTED
    val caption = when {
        progress != null -> stringResource(R.string.external_pool_checking_hint)
        connected && !vpn.mainSelectionCertain -> stringResource(
            if (vpn.hotSwitch?.phase == HotSwitchPhase.PREPARING) R.string.hot_switch_preparing_unknown_desc
            else R.string.hot_switch_uncertain_desc,
        )
        check == InternetCheck.OFFLINE -> stringResource(R.string.internet_network_hint)
        check?.title != null -> stringResource(R.string.internet_still_on)
        duration -> {
            val seconds = (trafficMetrics?.collectAsStateWithLifecycle()?.value?.connectedDurationSeconds
                ?: vpn.connectedDurationSeconds).coerceAtLeast(0L)
            String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        }
        vpn.state == VpnConnectionState.PAUSED -> {
            vpn.pausedAtHome?.let { stringResource(R.string.home_sleep_desc, it) } ?: run {
                val remaining = trafficMetrics?.collectAsStateWithLifecycle()?.value?.pausedRemainingSeconds
                    ?: vpn.pausedRemainingSeconds
                val until = System.currentTimeMillis() + remaining * 1_000L
                stringResource(R.string.ui_resumes_at, DateFormat.getTimeFormat(LocalContext.current).format(Date(until)))
            }
        }
        vpn.state == VpnConnectionState.STOPPING -> stringResource(R.string.status_stopping_desc)
        failed -> null
        state.refreshing || vpn.state != VpnConnectionState.DISCONNECTED -> stringResource(R.string.ui_wait)
        else -> stringResource(R.string.ui_direct)
    }
    if (caption != null) {
        Text(
            caption, Modifier.padding(top = 5.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = if (duration) MaterialTheme.typography.titleMedium.copy(
                fontFeatureSettings = "tnum", letterSpacing = 1.4.sp,
            ) else MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun RouteOverview(state: AppUiState, onServers: () -> Unit, onMode: () -> Unit) {
    val vpn = state.vpn
    val connected = vpn.state == VpnConnectionState.CONNECTED
    val selectedId = displayedServerId(state)
    val server = state.profile?.servers?.firstOrNull { it.id == selectedId }
    val mobile = (connected && vpn.effectiveRoutingProfile == EffectiveRoutingProfile.LTE) || server?.isMobileServer() == true
    val auto = state.automaticServer && !connected
    val uncertain = !vpn.mainSelectionCertain && selectedId == null
    val code = if (connected) vpn.serverCountryCode ?: server?.countryCode else server?.countryCode
    val country = localizedCountryName(code, LocalConfiguration.current.locales[0])
    val name = (server?.localizedName(LocalResources.current) ?: vpn.serverName.takeIf { connected })
        ?.removePrefix("🚀")?.trim()?.removePrefix(countryFlag(code))?.trim()?.takeIf(String::isNotEmpty)
    val title = when {
        uncertain -> stringResource(R.string.hot_switch_uncertain_title)
        auto -> stringResource(R.string.ui_smart_auto)
        mobile -> name ?: stringResource(R.string.selected_server_mobile_allowlist)
        else -> country ?: name ?: stringResource(R.string.select_server)
    }
    val subtitle = when {
        uncertain -> null
        auto -> stringResource(R.string.ui_country_auto)
        mobile -> stringResource(R.string.filter_mobile_allowlist)
        state.automaticServer -> name?.takeUnless { it == title }?.let { stringResource(R.string.ui_city_auto, it) }
            ?: stringResource(R.string.ui_smart_auto)
        else -> name?.takeUnless { it == title }
    }
    val colors = MaterialTheme.colorScheme
    val latency = selectedId?.let(state.serverPings::get)
    val ping = when {
        auto || uncertain || selectedId == null || selectedId == EXTERNAL_AUTO_ID -> null
        latency != null -> stringResource(R.string.ping_ms, latency.toInt())
        state.pingingServers && selectedId !in state.serverPings -> stringResource(R.string.server_ping_checking_short)
        else -> stringResource(R.string.not_available)
    }
    val scale = LocalDensity.current.fontScale
    LevikGroup {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val small = maxWidth < 324.dp * scale
            Row(
                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable(role = Role.Button, onClick = onServers)
                    .heightIn(min = 74.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                if (auto || uncertain || code == null) {
                    Box(Modifier.size(38.dp).background(colors.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                        Icon(painterResource(if (auto) R.drawable.lv_wand_sparkles else R.drawable.lv_globe), null,
                            Modifier.size(21.dp), tint = colors.primary)
                    }
                } else CountryFlag(code, Modifier.size(38.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontSize = 17.sp, lineHeight = 23.sp,
                        maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (subtitle != null) Text(
                        subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    if (small && ping != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            SignalBarsIndicator(latency)
                            Text(ping, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        }
                    }
                }
                if (!small && ping != null) {
                    SignalBarsIndicator(latency)
                    Text(ping, style = MaterialTheme.typography.bodyMedium)
                }
                Icon(painterResource(R.drawable.lv_chevron_right), null, Modifier.size(18.dp), colors.onSurfaceVariant)
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
        LevikRow(
            R.drawable.lv_waypoints, stringResource(R.string.ui_mode), onMode,
            value = stringResource(routingModeLabel(state.routingPreset, mobile)),
        )
        val traffic = state.lteTraffic
        if (traffic != null) {
            Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                Text(
                    stringResource(R.string.lte_traffic_usage) + " · " + formatBytes(traffic.usedBytes) +
                        " / " + formatLimitBytes(traffic.limitBytes),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (traffic.limitBytes > 0) {
                    LinearProgressIndicator(
                        progress = { (traffic.usedBytes.toFloat() / traffic.limitBytes).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeedOverview(
    state: AppUiState,
    trafficMetrics: StateFlow<VpnTrafficMetrics>?,
    onStats: () -> Unit,
    modifier: Modifier,
) {
    val vpn = state.vpn
    val scale = LocalDensity.current.fontScale
    val connected = vpn.state == VpnConnectionState.CONNECTED
    val metrics = if (connected && trafficMetrics != null) {
        trafficMetrics.collectAsStateWithLifecycle().value
    } else null
    val liveSpeedHistory = metrics?.liveSpeedHistory ?: state.liveSpeedHistory
    val connectedDurationSeconds = metrics?.connectedDurationSeconds ?: vpn.connectedDurationSeconds
    val downloadBytesPerSecond = metrics?.downloadBytesPerSecond ?: vpn.downloadBytesPerSecond
    val uploadBytesPerSecond = metrics?.uploadBytesPerSecond ?: vpn.uploadBytesPerSecond
    val colors = MaterialTheme.colorScheme
    val locale = LocalConfiguration.current.locales[0]
    val samples = remember(liveSpeedHistory, connectedDurationSeconds, downloadBytesPerSecond, uploadBytesPerSecond) {
        speedWindow(liveSpeedHistory, connectedDurationSeconds,
            SpeedSample(downloadBytesPerSecond, uploadBytesPerSecond)).takeLast(28)
    }
    BoxWithConstraints(modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable(role = Role.Button, onClick = onStats)) {
        val stack = maxWidth < 244.dp * scale
        val showChart = !stack && maxWidth >= 356.dp * scale && connected && samples.size > 1
        val mbps = !connected || maxOf(downloadBytesPerSecond, uploadBytesPerSecond) >= 125_000L
        val unit = stringResource(if (mbps) R.string.rate_unit_mbps else R.string.rate_unit_kbps)
        val metric: @Composable (Boolean, Modifier) -> Unit = { download, itemModifier ->
            val accent = if (download) colors.primary else colors.tertiary
            val speed = if (download) downloadBytesPerSecond else uploadBytesPerSecond
            val rate = if (!connected) "—" else String.format(locale, "%.1f", speed * 8.0 / if (mbps) 1_000_000 else 1000)
            Row(itemModifier.padding(horizontal = 9.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(if (download) R.drawable.lv_arrow_down else R.drawable.lv_arrow_up),
                            null, Modifier.size(16.dp), accent)
                        Text(
                            stringResource(if (download) R.string.ui_receive else R.string.ui_send),
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        )
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(rate, style = MaterialTheme.typography.titleLarge)
                        Text(unit, Modifier.padding(top = 7.dp), style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant)
                    }
                }
                if (showChart) {
                    Canvas(Modifier.size(52.dp, 28.dp)) {
                        fun value(s: SpeedSample) = if (download) s.downloadBps else s.uploadBps
                        val max = samples.maxOf(::value).coerceAtLeast(1)
                        val path = Path()
                        samples.forEachIndexed { index, sample ->
                            val x = size.width * index / samples.lastIndex
                            val y = size.height * (1f - value(sample).toFloat() / max)
                            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(path, accent, style = Stroke(width = 1.3.dp.toPx()))
                        path.lineTo(size.width, size.height)
                        path.lineTo(0f, size.height)
                        path.close()
                        drawPath(path, Brush.verticalGradient(listOf(accent.copy(alpha = .35f), Color.Transparent)))
                    }
                }
            }
        }
        if (stack) {
            Column { metric(true, Modifier.fillMaxWidth()); metric(false, Modifier.fillMaxWidth()) }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                metric(true, Modifier.weight(1f))
                VerticalDivider(Modifier.height(46.dp))
                metric(false, Modifier.weight(1f))
            }
        }
    }
}
