package com.leviknet.vpn.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.leviknet.vpn.R
import com.leviknet.vpn.data.DailyTraffic
import com.leviknet.vpn.ui.theme.LevikBlue
import com.leviknet.vpn.vpn.VpnConnectionState
import com.leviknet.vpn.vpn.VpnSnapshot
import kotlinx.coroutines.flow.StateFlow
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

private enum class StatsPage { SESSION, HISTORY, APPS }

@Composable
internal fun StatsScreen(
    modifier: Modifier,
    vpn: VpnSnapshot,
    liveSpeedHistory: List<SpeedSample> = emptyList(),
    trafficHistory: List<DailyTraffic>,
    perAppTraffic: List<AppTrafficUsage>,
    onRunDiagnostics: () -> Unit,
    onAnalyzeAppTraffic: () -> Unit,
    onResetPerAppTrafficBaseline: () -> Unit,
    onClearTrafficHistory: () -> Unit,
    onExportTrafficHistory: () -> Unit,
    onHome: () -> Unit,
    onStatsNestedChanged: (Boolean) -> Unit,
    trafficMetrics: StateFlow<VpnTrafficMetrics>? = null,
) {
    var page by rememberSaveable { mutableStateOf(StatsPage.SESSION) }
    val nestedChanged by rememberUpdatedState(onStatsNestedChanged)
    LaunchedEffect(page) { nestedChanged(page != StatsPage.SESSION) }
    DisposableEffect(Unit) { onDispose { nestedChanged(false) } }
    val onBack = { page = StatsPage.SESSION }
    BackHandler(enabled = page != StatsPage.SESSION, onBack = onBack)

    val sessionScroll = rememberScrollState()
    if (page == StatsPage.APPS) {
        ApplicationUsage(modifier, perAppTraffic, onBack, onAnalyzeAppTraffic, onResetPerAppTrafficBaseline)
        return
    }
    val scroll = if (page == StatsPage.SESSION) sessionScroll else rememberScrollState()
    Column(modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 20.dp)) {
        if (page == StatsPage.HISTORY) {
            TrafficHistory(
                trafficHistory, onBack, onExportTrafficHistory, onClearTrafficHistory,
            )
        } else {
            LevikHeader(stringResource(R.string.nav_stats)) {
                IconButton(onClick = { page = StatsPage.HISTORY }) {
                    Icon(
                        painterResource(R.drawable.lv_history),
                        stringResource(R.string.stats_history),
                        Modifier.size(22.dp),
                    )
                }
            }
            if (vpn.state == VpnConnectionState.CONNECTED) {
                ConnectedSessionStats(vpn, liveSpeedHistory, trafficMetrics)
            } else {
                EmptySession(onHome)
            }
            Spacer(Modifier.height(14.dp))
            LevikGroup {
                LevikRow(
                    icon = R.drawable.lv_chart_column, title = stringResource(R.string.stats_apps),
                    onClick = { page = StatsPage.APPS },
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                StatsDivider(64)
                LevikRow(
                    icon = R.drawable.lv_activity, title = stringResource(R.string.diagnostics_title),
                    onClick = onRunDiagnostics, tint = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
        Spacer(Modifier.height(22.dp))
    }
}

@Composable
internal fun UsageMeter(fraction: Float, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f)),
    ) {
        Box(
            Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f)).clip(CircleShape)
                .background(Brush.horizontalGradient(listOf(LevikBlue, Color(0xFF5EBBFF)))),
        )
    }
}

@Composable
private fun EmptySession(onHome: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 32.dp, horizontal = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val primary = MaterialTheme.colorScheme.primary
        Icon(
            painterResource(R.drawable.lv_activity), null,
            Modifier.size(64.dp).clip(RoundedCornerShape(22.dp)).background(primary.copy(alpha = 0.12f)).padding(15.dp),
            tint = primary,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            stringResource(R.string.stats_idle), style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.stats_idle_body), textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(22.dp))
        Button(onClick = onHome, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp), shape = RoundedCornerShape(18.dp)) {
            Text(stringResource(R.string.stats_home), fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun StatsHeading(title: String) {
    Text(
        title, Modifier.padding(start = 2.dp, top = 18.dp, bottom = 10.dp), fontWeight = FontWeight.Bold,
        fontSize = 17.sp, lineHeight = 23.sp,
    )
}

@Composable
private fun StatsDivider(start: Int = 54) {
    HorizontalDivider(Modifier.padding(start = start.dp, end = 14.dp))
}

@Composable
private fun compactStats(): Boolean {
    val width = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width
    return with(LocalDensity.current) { fontScale > 1.22f || width.toDp() < 350.dp }
}

@Composable
private fun StatsValue(
    @DrawableRes icon: Int,
    label: String,
    value: String,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    detail: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val compact = compactStats()
    Row(
        Modifier.fillMaxWidth()
            .then(
                if (onClick == null) Modifier
                else Modifier.clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = onClick),
            )
            .heightIn(min = if (onClick == null) 52.dp else 59.dp)
            .padding(horizontal = 17.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val iconModifier = if (onClick == null) Modifier.size(22.dp) else Modifier.size(34.dp)
            .clip(RoundedCornerShape(11.dp)).background(tint.copy(alpha = 0.1f)).padding(7.dp)
        Icon(painterResource(icon), null, iconModifier, tint = tint)
        Spacer(Modifier.width(13.dp))
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 15.sp, lineHeight = 21.sp)
            if (compact) Text(value, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            if (detail != null) {
                Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!compact) {
            Spacer(Modifier.width(8.dp))
            Text(value, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun ConnectedSessionStats(
    vpn: VpnSnapshot,
    fallbackHistory: List<SpeedSample>,
    trafficMetrics: StateFlow<VpnTrafficMetrics>?,
) {
    val metrics = trafficMetrics?.collectAsStateWithLifecycle()?.value
    val history = metrics?.liveSpeedHistory ?: fallbackHistory
    val seconds = (metrics?.connectedDurationSeconds ?: vpn.connectedDurationSeconds).coerceAtLeast(0)
    val downloadBps = metrics?.downloadBytesPerSecond ?: vpn.downloadBytesPerSecond
    val uploadBps = metrics?.uploadBytesPerSecond ?: vpn.uploadBytesPerSecond
    val downloadedBytes = metrics?.downloadedBytes ?: vpn.downloadedBytes
    val uploadedBytes = metrics?.uploadedBytes ?: vpn.uploadedBytes
    SessionSpeed(downloadBps, uploadBps, seconds, history)
    StatsHeading(stringResource(R.string.stats_current))
    LevikGroup {
        StatsValue(
            R.drawable.lv_clock_3, stringResource(R.string.stats_duration),
            String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60),
        )
        StatsDivider()
        StatsValue(
            R.drawable.lv_arrow_down, stringResource(R.string.stats_received),
            formatBytes(downloadedBytes), MaterialTheme.colorScheme.primary,
        )
        StatsDivider()
        StatsValue(
            R.drawable.lv_arrow_up, stringResource(R.string.stats_uploaded),
            formatBytes(uploadedBytes), MaterialTheme.colorScheme.tertiary,
        )
    }
}

@Composable
private fun SessionSpeed(
    downloadBytesPerSecond: Long,
    uploadBytesPerSecond: Long,
    connectedDurationSeconds: Long,
    history: List<SpeedSample>,
) {
    val downTint = MaterialTheme.colorScheme.primary
    val upTint = MaterialTheme.colorScheme.tertiary
    Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.speed), Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Box(Modifier.size(7.dp).clip(CircleShape).background(upTint))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.stats_now), color = upTint, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
    Spacer(Modifier.height(14.dp))
    if (compactStats()) {
        SpeedNumber(true, downloadBytesPerSecond, downTint, Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        SpeedNumber(false, uploadBytesPerSecond, upTint, Modifier.fillMaxWidth())
    } else {
        Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            SpeedNumber(true, downloadBytesPerSecond, downTint, Modifier.weight(1f))
            Box(Modifier.width(1.dp).height(62.dp).background(MaterialTheme.colorScheme.outlineVariant))
            SpeedNumber(false, uploadBytesPerSecond, upTint, Modifier.weight(1f).padding(start = 15.dp))
        }
    }
    Spacer(Modifier.height(10.dp))
    val timeline = remember(history, connectedDurationSeconds, downloadBytesPerSecond, uploadBytesPerSecond) {
        speedWindow(history, connectedDurationSeconds, SpeedSample(downloadBytesPerSecond, uploadBytesPerSecond))
    }
    SpeedChart(timeline, downTint, upTint)
}

/** Use timestamps, since background sampling and quick successive VPN updates are not periodic. */
internal fun speedWindow(history: List<SpeedSample>, sessionSeconds: Long, current: SpeedSample): List<SpeedSample> {
    val start = current.timestamp - sessionSeconds.coerceIn(0L, 60L) * 1000L
    return history.filter { it.timestamp in start until current.timestamp } + current
}

private fun megabits(bytesPerSecond: Long): Float = bytesPerSecond.coerceAtLeast(0) / 125_000f

@Composable
private fun SpeedNumber(download: Boolean, rate: Long, tint: Color, modifier: Modifier) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painterResource(if (download) R.drawable.lv_arrow_down else R.drawable.lv_arrow_up),
                null, Modifier.size(16.dp), tint = tint,
            )
            Spacer(Modifier.width(5.dp))
            Text(
                stringResource(if (download) R.string.stats_down else R.string.stats_up),
                color = muted, fontSize = 14.sp, lineHeight = 19.sp,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                String.format(LocalConfiguration.current.locales[0], "%.1f", megabits(rate)),
                fontWeight = FontWeight.Bold, fontSize = 31.sp, lineHeight = 39.sp, letterSpacing = (-1.2).sp,
            )
            Text(
                stringResource(R.string.rate_unit_mbps), Modifier.padding(top = 14.dp), color = muted,
                fontSize = 13.sp, lineHeight = 18.sp,
            )
        }
    }
}

@Composable
private fun SpeedChart(samples: List<SpeedSample>, down: Color, up: Color) {
    val last = samples.last().timestamp
    val peak = samples.maxOf { megabits(max(it.downloadBps, it.uploadBps)) }
    val gridStep = when {
        peak <= 1f -> 0.25f
        peak <= 10f -> 2.5f
        peak <= 20f -> 5f
        peak <= 40f -> 10f
        peak <= 100f -> 25f
        else -> 25f * ceil(peak / 100f)
    }
    val top = gridStep * 4f
    val locale = LocalConfiguration.current.locales[0]
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val grid = MaterialTheme.colorScheme.outlineVariant
    val compact = compactStats()
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { }, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f).padding(start = 4.dp, top = 9.dp)) {
            Canvas(Modifier.fillMaxWidth().height(160.dp)) {
                val w = size.width
                val h = size.height
                val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx()))
                repeat(5) { line ->
                    val y = line * h / 4
                    drawLine(grid, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx(), pathEffect = dash)
                }
                fun plot(tint: Color, value: (SpeedSample) -> Long) {
                    val path = Path()
                    var firstX = 0f
                    var previous = Offset.Zero
                    samples.forEachIndexed { index, sample ->
                        val x = w * (1f - (last - sample.timestamp) / 60_000f).coerceIn(0f, 1f)
                        val y = h * (1f - megabits(value(sample)) / top)
                        if (index == 0) {
                            firstX = x
                            path.moveTo(x, y)
                        } else {
                            val mid = (previous.x + x) / 2f
                            path.cubicTo(mid, previous.y, mid, y, x, y)
                        }
                        previous = Offset(x, y)
                    }
                    drawPath(path, tint, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
                    path.lineTo(w, h)
                    path.lineTo(firstX, h)
                    path.close()
                    drawPath(path, Brush.verticalGradient(listOf(tint.copy(alpha = 0.32f), tint.copy(alpha = 0.02f))))
                    drawCircle(tint.copy(alpha = 0.19f), 7.dp.toPx(), previous)
                    drawCircle(tint, 3.dp.toPx(), previous)
                }
                plot(down, SpeedSample::downloadBps)
                plot(up, SpeedSample::uploadBps)
            }
            Row(Modifier.fillMaxWidth().padding(top = 13.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                val marks = if (compact) listOf(60, 30) else listOf(60, 45, 30, 15)
                marks.forEach { Text(stringResource(R.string.stats_ago, it), color = muted, fontSize = 12.sp) }
                Text(stringResource(R.string.stats_now), color = muted, fontSize = 12.sp)
            }
        }
        Column(
            Modifier.height(178.dp), verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.End,
        ) {
            repeat(5) { index ->
                val value = gridStep * (4 - index)
                val label = when {
                    value == value.toInt().toFloat() -> value.toInt().toString()
                    gridStep < 1f -> String.format(locale, "%.2f", value)
                    else -> String.format(locale, "%.1f", value)
                }
                Text(label, color = muted, fontSize = 12.sp, lineHeight = 18.sp)
            }
        }
    }
}

private val DailyTraffic.total: Long get() = downloadedBytes + uploadedBytes

/** Missing calendar days stay empty instead of pulling older usage into the selected period. */
internal fun trafficWindow(history: List<DailyTraffic>, days: Int, today: LocalDate): List<DailyTraffic> {
    val byDate = history.associateBy(DailyTraffic::date)
    return List(days) { index ->
        val date = today.minusDays((days - 1 - index).toLong()).toString()
        byDate[date] ?: DailyTraffic(date)
    }
}

@Composable
private fun TrafficHistory(
    history: List<DailyTraffic>,
    onBack: () -> Unit,
    onExport: () -> Unit,
    onClear: () -> Unit,
) {
    var days by rememberSaveable { mutableStateOf(7) }
    var expandedDay by rememberSaveable { mutableStateOf<String?>(null) }
    val today = LocalDate.now()
    val values = remember(history, days, today) { trafficWindow(history, days, today) }
    val locale = LocalConfiguration.current.locales[0]
    val dateFormat = remember(locale) { DateTimeFormatter.ofPattern("d MMMM", locale) }
    val first = today.minusDays((days - 1).toLong())
    val from = if (first.month == today.month) first.dayOfMonth.toString() else first.format(dateFormat)
    LevikHeader(stringResource(R.string.stats_history), onBack = onBack) {
        IconButton(onClick = onExport, enabled = history.isNotEmpty()) {
            Icon(
                painterResource(R.drawable.lv_download),
                stringResource(R.string.traffic_history_export_btn),
                Modifier.size(22.dp),
            )
        }
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surface).padding(4.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        listOf(7 to R.string.traffic_history_7d, 30 to R.string.traffic_history_30d).forEach { (period, label) ->
            val selected = days == period
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                    .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent)
                    .selectable(selected, role = Role.Tab, onClick = { days = period })
                    .heightIn(min = 45.dp).padding(horizontal = 8.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(label), fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
    Spacer(Modifier.height(24.dp))
    LargeTotal("$from–${today.format(dateFormat)}", formatBytes(values.sumOf { it.total }))
    Spacer(Modifier.height(14.dp))
    TrafficHistogram(values, locale)
    StatsHeading(stringResource(R.string.stats_daily))
    val entries = values.asReversed().filter { it.total > 0L }
    LevikGroup {
        if (entries.isEmpty()) {
            Text(
                stringResource(R.string.traffic_history_empty), Modifier.padding(18.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        entries.forEachIndexed { index, item ->
            if (index != 0) StatsDivider(64)
            val detail = if (item.date == expandedDay) {
                "↓ ${formatBytes(item.downloadedBytes)}   ↑ ${formatBytes(item.uploadedBytes)}"
            } else null
            StatsValue(
                R.drawable.lv_calendar_days,
                LocalDate.parse(item.date).format(dateFormat),
                formatBytes(item.total),
                detail = detail,
                onClick = { expandedDay = item.date.takeUnless { it == expandedDay } },
            )
        }
    }
    Text(
        stringResource(R.string.stats_history_device), Modifier.padding(top = 16.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
    )
    if (history.isNotEmpty()) {
        TextButton(
            onClick = onClear,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) { Text(stringResource(R.string.traffic_history_clear_btn)) }
    }
}

@Composable
private fun LargeTotal(label: String, total: String) {
    Column(Modifier.padding(horizontal = 3.dp)) {
        Text(label, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(total, fontWeight = FontWeight.Bold, fontSize = 36.sp, lineHeight = 46.sp, letterSpacing = (-1.2).sp)
    }
}

@Composable
private fun TrafficHistogram(values: List<DailyTraffic>, locale: Locale) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    val download = MaterialTheme.colorScheme.primary
    val upload = MaterialTheme.colorScheme.tertiary
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val peak = values.maxOf { it.total }.coerceAtLeast(1L).toFloat()
    val weekly = values.size == 7
    val compact = compactStats()
    Box(Modifier.fillMaxWidth().padding(horizontal = 3.dp).height(155.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            repeat(4) { i ->
                val y = size.height * i / 3f
                drawLine(grid, Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
            }
        }
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.Bottom) {
            values.forEach { entry ->
                Column(
                    Modifier.weight(1f).padding(horizontal = if (weekly) 8.dp else 1.dp)
                        .fillMaxHeight(0.94f * entry.total / peak)
                        .clip(RoundedCornerShape(if (weekly) 8.dp else 3.dp)),
                ) {
                    if (entry.uploadedBytes > 0L) {
                        Spacer(Modifier.fillMaxWidth().weight(entry.uploadedBytes.toFloat()).background(upload))
                    }
                    if (entry.downloadedBytes > 0L) {
                        Spacer(
                            Modifier.fillMaxWidth().weight(entry.downloadedBytes.toFloat())
                                .background(Brush.verticalGradient(listOf(download, LevikBlue))),
                        )
                    }
                }
            }
        }
    }
    if (weekly) {
        Row(Modifier.fillMaxWidth().padding(top = 5.dp)) {
            values.forEach { entry ->
                val day = LocalDate.parse(entry.date).dayOfWeek
                val label = day.getDisplayName(if (compact) TextStyle.NARROW else TextStyle.SHORT, locale)
                Text(
                    label.replaceFirstChar { it.titlecase(locale) }, Modifier.weight(1f), textAlign = TextAlign.Center,
                    color = muted, fontSize = 13.sp,
                )
            }
        }
    }
    FlowRow(
        Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        listOf(R.string.stats_down to download, R.string.stats_up to upload).forEach { (label, color) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(label), color = muted, fontSize = 14.sp)
            }
        }
    }
}

private val AppTrafficUsage.total: Long get() = rxBytes + txBytes

@Composable
private fun ApplicationUsage(
    modifier: Modifier,
    apps: List<AppTrafficUsage>,
    onBack: () -> Unit,
    onAnalyze: () -> Unit,
    onReset: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val rows = remember(apps) { apps.distinctBy { it.packageName }.filter { it.total > 0L } }
    val peak = rows.maxOfOrNull { it.total }?.toFloat() ?: 1f
    LazyColumn(
        modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 22.dp),
    ) {
        item {
            LevikHeader(stringResource(R.string.stats_apps), onBack = onBack) {
                if (apps.isNotEmpty()) {
                    IconButton(onClick = onAnalyze) {
                        Icon(painterResource(R.drawable.lv_refresh_cw), stringResource(R.string.stats_refresh_apps), Modifier.size(22.dp))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp)) {
                Icon(painterResource(R.drawable.lv_info), null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.stats_apps_detail), color = colors.onSurfaceVariant, fontSize = 14.sp)
            }
            Spacer(Modifier.height(26.dp))
            if (rows.isNotEmpty()) {
                LargeTotal(stringResource(R.string.stats_since_start), formatBytes(rows.sumOf { it.total }))
                StatsHeading(stringResource(R.string.stats_apps_breakdown))
            } else {
                LevikGroup {
                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(
                            stringResource(if (apps.isEmpty()) R.string.stats_apps_load else R.string.stats_apps_unavailable),
                            color = colors.onSurfaceVariant, fontSize = 15.sp,
                        )
                        Button(
                            onClick = onAnalyze, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                            shape = RoundedCornerShape(18.dp),
                        ) { Text(stringResource(R.string.per_app_load_btn), textAlign = TextAlign.Center) }
                    }
                }
            }
        }
        itemsIndexed(rows, key = { _, app -> app.packageName }) { index, app ->
            val top = if (index == 0) 22.dp else 0.dp
            val bottom = if (index == rows.lastIndex) 22.dp else 0.dp
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom))
                    .background(colors.surface),
            ) {
                if (index > 0) StatsDivider(64)
                AppUsageRow(app, app.total / peak)
            }
        }
        if (apps.isNotEmpty()) {
            item {
                Spacer(Modifier.height(20.dp))
                Surface(
                    onClick = onReset,
                    color = colors.surfaceVariant,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(R.string.stats_restart), fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 16.dp, horizontal = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AppUsageRow(app: AppTrafficUsage, fraction: Float) {
    val compact = compactStats()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 75.dp).padding(horizontal = 17.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val icon = app.icon
        if (icon != null) {
            val bitmap = remember(icon) { icon.toBitmap(96, 96).asImageBitmap() }
            Image(bitmap, null, Modifier.size(35.dp))
        } else {
            Icon(painterResource(R.drawable.lv_chart_column), null, Modifier.size(35.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.width(13.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(app.label, fontWeight = FontWeight.Medium, fontSize = 15.sp)
            if (compact) Text(formatBytes(app.total), fontWeight = FontWeight.Bold, fontSize = 15.sp)
            UsageMeter(fraction, Modifier.height(5.dp))
        }
        if (!compact) {
            Spacer(Modifier.width(12.dp))
            Text(formatBytes(app.total), fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
    }
}
