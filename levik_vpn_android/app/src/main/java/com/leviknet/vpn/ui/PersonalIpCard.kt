package com.leviknet.vpn.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.R
import com.leviknet.vpn.core.network.CatalogPaymentMethod
import com.leviknet.vpn.core.network.PersonalUsage
import com.leviknet.vpn.core.network.SubscriptionSummary
import com.leviknet.vpn.vpn.localizedCountryName
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date

@Composable
internal fun PersonalIpCard(
    subscription: SubscriptionSummary,
    methods: List<CatalogPaymentMethod>,
    loading: Boolean,
    onRefresh: () -> Unit,
    onLoadMethods: () -> Unit,
    onPurchase: (String, String, String) -> Unit,
    onOrders: () -> Unit,
    onSupport: () -> Unit,
    onRoutes: () -> Unit,
) {
    val ip = subscription.personalIp ?: return
    val direct = BuildConfig.EXTERNAL_PURCHASES_ENABLED
    if (ip.state !in setOf("available", "waiting", "active", "suspended")) return
    if (ip.state == "available" && (!direct || !ip.canBuy) && !ip.refundPending) return
    val options = methods.filter { it.supported }
    val id = subscription.uuid
    var expanded by rememberSaveable(id, ip.state, ip.refundPending) { mutableStateOf(false) }
    var picking by rememberSaveable(id, ip.state) { mutableStateOf(false) }
    var choice by rememberSaveable(id, ip.state) { mutableStateOf("") }
    var method by rememberSaveable(id) { mutableStateOf("") }
    var checkOrder by rememberSaveable(id, ip.state) { mutableStateOf(false) }
    var copied by rememberSaveable(id, ip.address) { mutableStateOf(false) }
    val region = if (ip.canBuy) choice.takeIf { it in ip.regions } else ip.country
    val payment = options.firstOrNull { it.id == method } ?: options.firstOrNull()
    val waiting = ip.state == "waiting"
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val status = when {
        ip.refundPending -> R.string.pip_refund
        waiting && ip.address != null -> R.string.pip_renewing
        waiting -> R.string.pip_waiting
        ip.state == "suspended" -> R.string.pip_paused
        ip.state == "active" -> R.string.pip_active
        else -> R.string.pip_isp
    }
    LevikGroup {
        Column(
            Modifier.fillMaxWidth().background(Brush.linearGradient(listOf(
                colors.primary.copy(alpha = .09f), colors.surfaceContainer,
            ))).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(shape = MaterialTheme.shapes.medium, color = colors.primaryContainer) {
                    Icon(painterResource(R.drawable.lv_globe), null, Modifier.padding(10.dp).size(22.dp),
                        tint = colors.onPrimaryContainer)
                }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.pip_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(stringResource(status), color = colors.primary, style = MaterialTheme.typography.labelMedium)
                }
                IconButton(onClick = onRefresh, enabled = !loading) {
                    if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Icon(painterResource(R.drawable.lv_refresh_cw), stringResource(R.string.content_refresh), Modifier.size(20.dp))
                }
            }
            if (ip.address != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(ip.address, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    TextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)?.let {
                            it.setPrimaryClip(ClipData.newPlainText("IP", ip.address))
                            copied = true
                        }
                    }) { Text(stringResource(if (copied) R.string.sharing_copied else R.string.pip_copy)) }
                }
            } else {
                Text(stringResource(R.string.pip_desc), style = MaterialTheme.typography.bodyMedium)
            }
            if (ip.country != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CountryFlag(ip.country, Modifier.size(28.dp))
                    Column {
                        Text(countryName(ip.country), fontWeight = FontWeight.Medium)
                        ip.until?.let { IpNote(stringResource(R.string.pip_until, formatDate(it))) }
                    }
                }
            }
            if (ip.usage != null) IpUsage(ip.usage) else IpNote(stringResource(R.string.pip_limits))
            if (direct && ip.address != null && ip.state != "suspended") {
                OutlinedButton(onClick = onRoutes, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.pip_sites)) }
            }
            if (ip.refundPending || ip.state == "suspended") {
                if (ip.refundPending) IpNote(stringResource(R.string.pip_refund_note))
                TextButton(onClick = onSupport) { Text(stringResource(R.string.pip_support)) }
            } else if (waiting) {
                IpNote(stringResource(if (ip.address == null) R.string.pip_received else R.string.pip_renew_received))
            }
            if (direct && (waiting || checkOrder)) {
                if (checkOrder && !waiting) IpNote(stringResource(R.string.pip_check))
                TextButton(onClick = onOrders) { Text(stringResource(R.string.subscription_management_orders)) }
            }
            if (direct && (ip.canBuy || ip.canRenew)) {
                if (!expanded) {
                    Button(
                        onClick = { expanded = true; picking = ip.canBuy && region == null; onLoadMethods() },
                        enabled = !loading, modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(if (ip.canRenew) R.string.pip_renew_price else R.string.pip_buy, payment?.total(ip.priceRub) ?: ip.priceRub))
                    }
                } else {
                    ProfileDivider()
                    if (ip.canBuy) {
                        Text(stringResource(R.string.pip_country), fontWeight = FontWeight.SemiBold)
                        OutlinedButton(onClick = { picking = true }, modifier = Modifier.fillMaxWidth()) {
                            if (region != null) CountryFlag(region, Modifier.size(24.dp))
                            Text(region?.let { countryName(it) } ?: stringResource(R.string.pip_pick), Modifier.padding(horizontal = 8.dp))
                        }
                        if (picking) IpCountryPicker(ip.regions, region, { picking = false }) {
                            choice = it
                            picking = false
                        }
                    }
                    Text(stringResource(R.string.subscription_management_payment_method), fontWeight = FontWeight.SemiBold)
                    if (payment == null && !loading) {
                        IpNote(stringResource(R.string.subscription_management_payment_unavailable))
                        TextButton(onClick = onLoadMethods) { Text(stringResource(R.string.login_retry)) }
                    } else {
                        Column(Modifier.selectableGroup()) {
                            options.forEach { option ->
                                PaymentMethodRow(option, payment?.id == option.id, !loading) { method = option.id }
                            }
                        }
                    }
                    IpNote(stringResource(if (ip.canRenew) R.string.pip_renew_note else R.string.pip_activation_note))
                    Button(
                        enabled = !loading && region != null && payment != null,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (region != null && payment != null) {
                                expanded = false
                                checkOrder = true
                                onPurchase(id, region, payment.id)
                            }
                        },
                    ) { Text(stringResource(R.string.pip_checkout, payment?.total(ip.priceRub) ?: ip.priceRub)) }
                    TextButton(onClick = { expanded = false }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        }
    }
}

@Composable
private fun IpNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun countryName(code: String): String = when (code) {
    "US" -> stringResource(R.string.pip_us)
    "HK" -> stringResource(R.string.pip_hk)
    "KR" -> stringResource(R.string.pip_kr)
    else -> localizedCountryName(code, LocalConfiguration.current.locales[0]) ?: code
}

@Composable
private fun IpCountryPicker(regions: List<String>, current: String?, dismiss: () -> Unit, select: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.pip_pick)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                IpNote(stringResource(R.string.pip_hint))
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(128.dp), modifier = Modifier.heightIn(max = 360.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(regions, key = { it }) { code ->
                        val colors = MaterialTheme.colorScheme
                        Surface(
                            onClick = { select(code) }, shape = MaterialTheme.shapes.medium,
                            color = if (current == code) colors.primaryContainer else colors.surfaceContainerHighest,
                            border = BorderStroke(1.dp, if (current == code) colors.primary else colors.outlineVariant),
                        ) {
                            Row(
                                Modifier.heightIn(min = 60.dp).padding(8.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CountryFlag(code, Modifier.size(24.dp))
                                Text(countryName(code), style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
private fun IpUsage(usage: PersonalUsage) {
    val locale = LocalConfiguration.current.locales[0]
    val number = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }
    val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
    if (usage.limitBytes > 0) {
        Text(stringResource(R.string.pip_traffic, number.format(usage.usedBytes / 1e9), number.format(usage.limitBytes / 1e9)))
        UsageMeter((usage.usedBytes.toFloat() / usage.limitBytes).coerceIn(0f, 1f), Modifier.height(7.dp))
        if (usage.usedBytes >= usage.limitBytes) Text(stringResource(R.string.pip_limit), color = MaterialTheme.colorScheme.error)
    }
    if (usage.connectionLimit > 0) {
        Text(stringResource(R.string.pip_connections, usage.connections, usage.connectionLimit))
        UsageMeter((usage.connections.toFloat() / usage.connectionLimit).coerceIn(0f, 1f), Modifier.height(7.dp))
    }
    IpNote(stringResource(R.string.pip_updated, time.format(Date(usage.sampled * 1000)), time.format(Date(usage.resetAt * 1000))))
}
