package com.leviknet.vpn.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.leviknet.vpn.R
import com.leviknet.vpn.core.network.CatalogPaymentMethod
import com.leviknet.vpn.core.network.CatalogResponse
import com.leviknet.vpn.core.network.CatalogTariff
import com.leviknet.vpn.core.network.CreateOrderRequest
import com.leviknet.vpn.core.network.MobileAccountResponse
import com.leviknet.vpn.core.network.OrderSummary
import com.leviknet.vpn.core.network.SubscriptionSummary
import java.text.NumberFormat
import java.util.Locale

@Composable
internal fun SubscriptionManagementScreen(
    modifier: Modifier,
    account: MobileAccountResponse?,
    catalog: CatalogResponse?,
    loading: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onPurchase: (String, String?, String?, Int?, String) -> Unit,
    onContinueOrder: (Long) -> Unit,
    personalIpCard: @Composable (SubscriptionSummary) -> Unit = {},
) {
    val paymentMethods = catalog?.paymentMethods.orEmpty().filter { it.supported }
    var paymentMethodId by remember(catalog) {
        mutableStateOf(paymentMethods.firstOrNull()?.id.orEmpty())
    }
    val selectedPaymentMethod = paymentMethods.firstOrNull { it.id == paymentMethodId }
    val accountRequiredForNewPurchase = catalog?.accountRequiredForNewPurchase == true

    LazyColumn(
        modifier = modifier.fillMaxSize().wrapContentWidth().widthIn(max = 620.dp).fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 20.dp,
            top = 6.dp,
            end = 20.dp,
            bottom = 28.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 68.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack, enabled = !loading) {
                    Icon(
                        painter = painterResource(R.drawable.lv_arrow_left),
                        contentDescription = stringResource(R.string.subscription_management_back),
                    )
                }
                Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                    Text(
                        text = stringResource(R.string.subscription_management_title),
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = account?.user?.userLabel
                            ?: stringResource(R.string.profile_offline_access),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                IconButton(onClick = onRefresh, enabled = !loading) {
                    Icon(
                        painter = painterResource(R.drawable.lv_refresh_cw),
                        contentDescription = stringResource(R.string.content_refresh),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        item {
            ProfileNote(
                R.drawable.lv_shield_check,
                if (accountRequiredForNewPurchase) R.string.subscription_management_account_required
                else R.string.subscription_management_no_telegram,
            )
        }

        item { SectionTitle(stringResource(R.string.subscription_management_current)) }

        if (account?.subscriptions.isNullOrEmpty()) {
            item {
                EmptyManagementCard(
                    title = stringResource(R.string.subscription_management_no_subscription),
                    description = stringResource(R.string.subscription_management_no_subscription_description),
                )
            }
        } else {
            items(account.subscriptions, key = SubscriptionSummary::uuid) { subscription ->
                ManagedSubscriptionCard(
                    subscription = subscription,
                    catalog = catalog,
                    paymentMethodId = paymentMethodId,
                    loading = loading,
                    onPurchase = onPurchase,
                )
                if (subscription.personalIp != null) {
                    Spacer(Modifier.height(12.dp))
                    personalIpCard(subscription)
                }
            }
        }

        item { SectionTitle(stringResource(R.string.subscription_management_payment_method)) }

        when {
            loading && catalog == null -> item {
                LevikGroup {
                    Row(
                        modifier = Modifier.padding(20.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
            }
            catalog == null -> item {
                EmptyManagementCard(
                    title = stringResource(R.string.subscription_management_catalog_error),
                    description = stringResource(R.string.subscription_management_catalog_error_description),
                    actionLabel = stringResource(R.string.login_retry),
                    onAction = onRefresh,
                )
            }
            paymentMethods.isEmpty() -> item {
                EmptyManagementCard(
                    title = stringResource(R.string.subscription_management_payment_unavailable),
                    description = stringResource(R.string.subscription_management_payment_unavailable_description),
                )
            }
            else -> item {
                LevikGroup {
                    Column(Modifier.selectableGroup()) {
                        if (selectedPaymentMethod?.fixedTotal == true) {
                            Text(
                                stringResource(R.string.payment_single),
                                modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        paymentMethods.forEachIndexed { index, method ->
                            if (index > 0) ProfileDivider()
                            PaymentMethodRow(
                                method = method,
                                selected = method.id == paymentMethodId,
                                enabled = !loading,
                                onSelected = { paymentMethodId = method.id },
                            )
                        }
                    }
                }
            }
        }

        item { SectionTitle(stringResource(R.string.subscription_management_plans)) }

        val tariffs = catalog?.tariffs.orEmpty().filter {
            it.purchaseEnabled && it.periods.isNotEmpty()
        }.map { tariff ->
            tariff to checkoutSubscription(tariff.id, account?.subscriptions.orEmpty())
        }.filter { (_, subscription) -> !accountRequiredForNewPurchase || subscription != null }
        if (catalog != null && tariffs.isEmpty()) {
            item {
                EmptyManagementCard(
                    title = stringResource(R.string.subscription_management_plans_unavailable),
                    description = stringResource(R.string.subscription_management_plans_unavailable_description),
                )
            }
        } else {
            items(tariffs, key = { (tariff, _) -> tariff.id }) { (tariff, subscription) ->
                TariffPurchaseCard(
                    tariff = tariff,
                    subscription = subscription,
                    paymentMethod = selectedPaymentMethod,
                    discountPercent = if (subscription == null || subscription.actions.chooseTariff) {
                        catalog?.purchaseDiscountPercent ?: 0
                    } else 0,
                    loading = loading,
                    onPurchase = onPurchase,
                )
            }
        }

        item { SectionTitle(stringResource(R.string.subscription_management_orders)) }

        if (account?.orders.isNullOrEmpty()) {
            item {
                EmptyManagementCard(
                    title = stringResource(R.string.subscription_management_orders_empty),
                    description = stringResource(R.string.subscription_management_orders_empty_description),
                )
            }
        } else {
            items(account.orders, key = OrderSummary::id) { order ->
                OrderCard(
                    order = order,
                    loading = loading,
                    onContinue = { onContinueOrder(order.id) },
                )
            }
        }
    }
}

@Composable
private fun ManagedSubscriptionCard(
    subscription: SubscriptionSummary,
    catalog: CatalogResponse?,
    paymentMethodId: String,
    loading: Boolean,
    onPurchase: (String, String?, String?, Int?, String) -> Unit,
) {
    val tariff = catalog?.tariffs?.firstOrNull { it.id == subscription.tariffId }
    val method = catalog?.paymentMethods?.firstOrNull { it.id == paymentMethodId && it.supported }
    val slot = catalog?.addons?.firstOrNull { it.id == "slot_addon" && it.enabled }
    var renewalMonths by remember(subscription.uuid, tariff) {
        mutableIntStateOf(tariff?.periods?.firstOrNull()?.months ?: 0)
    }

    LevikGroup {
        ProfilePass(subscription, profile = null)
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ManagementMetric(
                label = stringResource(R.string.profile_traffic),
                value = if (subscription.lteStatus == "unknown") stringResource(R.string.access_data_unknown) else stringResource(
                    R.string.subscription_management_usage,
                    formatBytes(subscription.traffic.usedBytes),
                    formatLimitBytes(subscription.traffic.limitBytes),
                ),
            )
            if (subscription.lteStatus != "unknown" && subscription.traffic.limitBytes > 0) {
                UsageMeter(subscription.traffic.usedBytes.toFloat() / subscription.traffic.limitBytes, Modifier.height(7.dp))
            }
            ManagementMetric(
                label = stringResource(R.string.profile_devices),
                value = if (subscription.devicesAvailable == false) stringResource(R.string.not_available) else "${subscription.devices.used} / ${subscription.devices.limit}",
            )

            if (subscription.devicesAvailable != false && subscription.devices.limit > 0) {
                UsageMeter(subscription.devices.used.toFloat() / subscription.devices.limit, Modifier.height(7.dp))
            }

            if (subscription.actions.renew && !subscription.actions.chooseTariff && tariff != null) {
                Text(
                    text = stringResource(R.string.subscription_management_renewal_period),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    tariff.periods.forEach { period ->
                        FilterChip(
                            selected = renewalMonths == period.months,
                            onClick = { renewalMonths = period.months },
                            enabled = !loading,
                            label = {
                                Text(
                                    text = stringResource(
                                        R.string.subscription_management_period_price,
                                        period.title,
                                        method?.total(period.amountRub) ?: period.amountRub,
                                    ),
                                )
                            },
                        )
                    }
                }
                Button(
                    onClick = {
                        onPurchase(
                            "access_renewal",
                            subscription.uuid,
                            tariff.id,
                            renewalMonths,
                            paymentMethodId,
                        )
                    },
                    enabled = !loading && renewalMonths > 0 && paymentMethodId.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.lv_refresh_cw),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    val period = tariff.periods.find { it.months == renewalMonths }
                    Text(
                        if (period != null && method?.fixedTotal == true) {
                            stringResource(R.string.subscription_management_renew_for, method.total(period.amountRub))
                        } else stringResource(R.string.subscription_management_renew),
                    )
                }
            }

            if (subscription.actions.slotAddon || subscription.actions.trafficAddon) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (subscription.actions.slotAddon && (method?.fixedTotal != true || slot != null)) {
                        OutlinedButton(
                            onClick = {
                                onPurchase(
                                    "slot_addon",
                                    subscription.uuid,
                                    null,
                                    null,
                                    paymentMethodId,
                                )
                            },
                            enabled = !loading && paymentMethodId.isNotBlank(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.lv_monitor_smartphone),
                                contentDescription = null,
                                modifier = Modifier.size(17.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            val label = stringResource(R.string.subscription_buy_slots_btn)
                            Text(
                                if (slot != null && method?.fixedTotal == true) {
                                    stringResource(R.string.subscription_management_period_price, label, method.total(slot.priceFor(subscription.tariffId)))
                                } else label,
                            )
                        }
                    }
                    if (subscription.actions.trafficAddon) {
                        val packs = catalog?.addons.orEmpty().filter {
                            it.enabled && it.trafficDeltaBytes > 0 && CreateOrderRequest.isTrafficPack(it.id)
                        }
                        val choices = if (method?.fixedTotal == true) packs else packs.ifEmpty { listOf(null) }
                        choices.forEach { pack ->
                            OutlinedButton(
                                onClick = {
                                    onPurchase(
                                        pack?.id ?: CreateOrderRequest.TRAFFIC_ADDON,
                                        subscription.uuid,
                                        null,
                                        null,
                                        paymentMethodId,
                                    )
                                },
                                enabled = !loading && paymentMethodId.isNotBlank(),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.lv_chart_no_axes_column),
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (pack == null) {
                                        stringResource(R.string.subscription_buy_traffic_btn)
                                    } else {
                                        stringResource(
                                            R.string.subscription_buy_traffic_pack_btn,
                                            formatBytes(pack.trafficDeltaBytes),
                                            method?.total(pack.amountRub) ?: pack.amountRub,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun checkoutSubscription(
    tariffId: String,
    subscriptions: List<SubscriptionSummary>,
): SubscriptionSummary? {
    val trial = subscriptions.firstOrNull { it.actions.chooseTariff }
    if (trial != null && tariffId in setOf("regular", "lte_solo", "multi")) return trial
    return subscriptions
        .filter { it.actions.renew && !it.actions.chooseTariff && it.tariffId == tariffId }
        .maxByOrNull { it.expireAt.orEmpty() }
}

@Composable
private fun TariffPurchaseCard(
    tariff: CatalogTariff,
    subscription: SubscriptionSummary?,
    paymentMethod: CatalogPaymentMethod?,
    discountPercent: Int,
    loading: Boolean,
    onPurchase: (String, String?, String?, Int?, String) -> Unit,
) {
    val paymentMethodId = paymentMethod?.id.orEmpty()
    fun price(amount: Int) = paymentMethod?.total(amount, discountPercent) ?: amount
    var months by remember(tariff.id) { mutableIntStateOf(tariff.periods.first().months) }
    val selectedPeriod = tariff.periods.firstOrNull { it.months == months }

    LevikGroup {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = tariff.title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = tariff.description,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.subscription_management_traffic_limit,
                        formatLimitBytes(tariff.trafficLimitBytes),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = stringResource(
                        R.string.subscription_management_device_limit,
                        tariff.deviceLimit,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                tariff.periods.forEach { period ->
                    FilterChip(
                        selected = months == period.months,
                        onClick = { months = period.months },
                        enabled = !loading,
                        label = {
                            Text(
                                stringResource(
                                    R.string.subscription_management_period_price,
                                    period.title,
                                    price(period.amountRub),
                                ),
                            )
                        },
                    )
                }
            }
            Button(
                onClick = {
                    onPurchase(
                        if (subscription == null) "access_purchase" else "access_renewal",
                        subscription?.uuid,
                        tariff.id,
                        selectedPeriod?.months,
                        paymentMethodId,
                    )
                },
                enabled = !loading && selectedPeriod != null && paymentMethodId.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(
                    painter = painterResource(R.drawable.lv_layers),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = selectedPeriod?.let {
                        val label = when {
                            subscription == null -> R.string.subscription_management_buy_for
                            subscription.actions.chooseTariff -> R.string.subscription_management_pay_for
                            else -> R.string.subscription_management_renew_for
                        }
                        stringResource(label, price(it.amountRub))
                    } ?: stringResource(R.string.purchase_continue),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
internal fun PaymentMethodRow(
    method: CatalogPaymentMethod,
    selected: Boolean,
    enabled: Boolean,
    onSelected: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clip(MaterialTheme.shapes.medium)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onSelected,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(method.title, fontWeight = FontWeight.SemiBold)
            if (method.feePercent > 0.0) {
                Text(
                    text = stringResource(
                        if (method.fixedTotal) R.string.payment_included else R.string.subscription_management_payment_fee,
                        method.feePercent,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun OrderCard(
    order: OrderSummary,
    loading: Boolean,
    onContinue: () -> Unit,
) {
    val pending = order.status.lowercase(Locale.ROOT) in setOf("pending", "pending_payment")
    LevikGroup {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(orderKindLabel(order.kind), fontWeight = FontWeight.Bold)
                Text(
                    text = formatDate(order.createdAt),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = stringResource(
                        R.string.subscription_management_amount,
                        NumberFormat.getIntegerInstance().format(order.amountRub),
                    ),
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = if (order.kind == "personal_ip" && order.status == "awaiting_operator")
                    stringResource(R.string.pip_activation_status) else orderStatusLabel(order.status),
                color = orderStatusColor(order.status),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            if (pending) {
                Button(
                    onClick = onContinue,
                    enabled = !loading,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.lv_globe),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.subscription_management_continue_payment))
                }
            }
        }
    }
}

@Composable
private fun ManagementMetric(label: String, value: String) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(text = value, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 10.dp).semantics { heading() },
    )
}

@Composable
private fun EmptyManagementCard(
    title: String,
    description: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    LevikGroup {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, fontWeight = FontWeight.Bold)
            Text(
                text = description,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (actionLabel != null && onAction != null) {
                Spacer(Modifier.height(2.dp))
                OutlinedButton(onClick = onAction) {
                    Icon(
                        painter = painterResource(R.drawable.lv_refresh_cw),
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
internal fun SubscriptionSummary.localizedSubscriptionStatus(): String = stringResource(
    when {
        lteExhausted && status.equals("active", true) && tariffId == "multi" -> R.string.access_regular_only
        lteExhausted -> R.string.access_limited
        status.equals("active", true) -> R.string.active
        status.equals("expired", true) -> R.string.expired
        status.equals("disabled", true) -> R.string.access_disabled
        else -> R.string.not_available
    },
)

@Composable
private fun orderKindLabel(kind: String): String = stringResource(
    when (kind.lowercase(Locale.ROOT)) {
        "personal_ip" -> R.string.pip_title
        "personal_renew" -> R.string.pip_renew
        "access_purchase" -> R.string.subscription_management_order_purchase
        "access_renewal" -> R.string.subscription_management_order_renewal
        "slot_addon" -> R.string.subscription_management_order_slots
        "traffic_addon" -> R.string.subscription_management_order_traffic
        else -> R.string.subscription_management_order_default
    },
)

@Composable
private fun orderStatusLabel(status: String): String = stringResource(
    when (status.lowercase(Locale.ROOT)) {
        "pending", "pending_payment" -> R.string.subscription_management_order_pending
        "paid", "delivered", "completed", "succeeded" -> R.string.subscription_management_order_paid
        "canceled", "cancelled" -> R.string.subscription_management_order_cancelled
        "expired" -> R.string.expired
        else -> R.string.subscription_management_order_processing
    },
)

@Composable
private fun orderStatusColor(status: String) = when (status.lowercase(Locale.ROOT)) {
    "paid", "delivered", "completed", "succeeded" -> MaterialTheme.colorScheme.primary
    "canceled", "cancelled", "expired" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
