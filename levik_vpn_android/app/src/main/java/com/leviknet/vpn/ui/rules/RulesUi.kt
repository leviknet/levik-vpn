package com.leviknet.vpn.ui.rules

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.leviknet.vpn.R
import com.leviknet.vpn.core.platform.RuleAction
import com.leviknet.vpn.data.RoutingPreset
import com.leviknet.vpn.ui.LevikGroup
import com.leviknet.vpn.ui.LevikHeader
import com.leviknet.vpn.ui.LevikRow
import com.leviknet.vpn.ui.LevikSheet
import com.leviknet.vpn.ui.routingModeLabel

@Composable
internal fun RulesEntryCard(onClick: () -> Unit) {
    LevikGroup {
        LevikRow(
            R.drawable.lv_list_filter, stringResource(R.string.rules_entry_title), onClick,
            subtitle = stringResource(R.string.rules_entry_body),
        )
    }
}

/** Categories and the user's own sites; every app, the extension and the router apply them. */
@Composable
internal fun RulesScreen(
    state: RulesUiState,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onSetCategory: (String, RuleAction?) -> Unit,
    onSetDomain: (String, RuleAction) -> Boolean,
    onRemoveDomain: (String) -> Unit,
    onOpenServiceRoutes: () -> Unit,
    serviceRouteState: String,
    serviceRouteDetail: String?,
    hasAppExclusions: Boolean,
    onOpenAppExclusions: () -> Unit,
    routingPreset: RoutingPreset,
    onOpenRouting: () -> Unit,
) {
    val russian = LocalConfiguration.current.locales[0].language == "ru"
    var editCategory by rememberSaveable { mutableStateOf<String?>(null) }
    var editDomain by rememberSaveable { mutableStateOf<String?>(null) }
    var add by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val rules = state.rules
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = colors.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                LazyColumn(
                    modifier = Modifier.widthIn(max = 680.dp).fillMaxSize(),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
                ) {
                    item {
                        LevikHeader(stringResource(R.string.rules_title), onBack = onClose) {
                            IconButton(onClick = onRefresh, enabled = !state.loading && !state.busy) {
                                if (state.loading || state.busy) {
                                    CircularProgressIndicator(Modifier.size(21.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(painterResource(R.drawable.lv_refresh_cw), stringResource(R.string.rules_refresh))
                                }
                            }
                        }
                        RulesNote(R.drawable.lv_cloud_check, stringResource(R.string.rules_sync_note))
                        RulesStatus(state)
                    }
                    if (rules != null) {
                        if (state.categories.isNotEmpty()) item {
                            RulesHeading(stringResource(R.string.rules_categories_title))
                            LevikGroup {
                                state.categories.forEachIndexed { index, category ->
                                    if (index > 0) RulesDivider()
                                    val (icon, tint) = when (category.id) {
                                        "banks" -> R.drawable.lv_landmark to colors.primary
                                        "payments" -> R.drawable.lv_credit_card to colors.secondary
                                        "government" -> R.drawable.lv_building_2 to colors.tertiary
                                        else -> R.drawable.lv_layers to colors.primary
                                    }
                                    LevikRow(
                                        icon, category.title.localized(russian), { editCategory = category.id },
                                        value = actionName(RuleAction.of(rules.categories[category.id])), tint = tint,
                                    )
                                }
                            }
                        }
                        item { RulesHeading(stringResource(R.string.rules_sites_title)) }
                        // A subscription can have hundreds of domains. Compose only the visible rows.
                        itemsIndexed(rules.domains, key = { _, rule -> rule.domain }) { index, rule ->
                            val radius = if (index == 0) 22.dp else 0.dp
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = radius, topEnd = radius))
                                    .background(colors.surfaceContainer),
                            ) {
                                if (index != 0) RulesDivider()
                                LevikRow(
                                    R.drawable.lv_globe, rule.domain, { editDomain = rule.domain },
                                    value = actionName(RuleAction.of(rule.action)), tint = colors.onSurfaceVariant,
                                )
                            }
                        }
                        item {
                            val radius = if (rules.domains.isEmpty()) 22.dp else 0.dp
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(radius, radius, 22.dp, 22.dp))
                                    .background(colors.surfaceContainer),
                            ) {
                                if (rules.domains.isNotEmpty()) RulesDivider()
                                LevikRow(
                                    R.drawable.lv_plus, stringResource(R.string.rules_add_site), { add = true },
                                    subtitle = if (rules.domains.isEmpty()) stringResource(R.string.rules_sites_empty) else null,
                                )
                            }
                            RulesNote(R.drawable.lv_info, stringResource(R.string.rules_priority_note))
                        }
                    }
                    item {
                        Spacer(Modifier.height(24.dp))
                        LevikGroup {
                            LevikRow(
                                R.drawable.lv_waypoints, stringResource(R.string.pd_base_mode), onOpenRouting,
                                value = stringResource(routingModeLabel(routingPreset, mobile = false)),
                                tint = colors.onSurfaceVariant,
                            )
                            RulesDivider()
                            val status = when {
                                serviceRouteDetail == "cache_limit" -> R.string.rules_routes_limit
                                serviceRouteState == "applied" -> R.string.rules_routes_applied
                                serviceRouteState == "suspended" && serviceRouteDetail == "lte_personal" -> R.string.rules_routes_lte_personal
                                serviceRouteState == "suspended" -> R.string.rules_routes_suspended
                                serviceRouteState == "pending" -> R.string.rules_routes_pending
                                serviceRouteState == "error" -> R.string.rules_routes_error
                                serviceRouteState == "unsupported" -> R.string.rules_routes_unsupported
                                else -> R.string.rules_routes_default
                            }
                            LevikRow(
                                R.drawable.lv_network, stringResource(R.string.rules_routes_title), onOpenServiceRoutes,
                                subtitle = stringResource(status),
                                trailing = { Icon(painterResource(R.drawable.lv_arrow_up_right), null, Modifier.size(19.dp)) },
                            )
                            if (hasAppExclusions) {
                                RulesDivider()
                                LevikRow(
                                    R.drawable.lv_split, stringResource(R.string.rules_review_apps), onOpenAppExclusions,
                                    subtitle = stringResource(R.string.rules_excluded_apps), tint = colors.error,
                                )
                            }
                        }
                        RulesNote(R.drawable.lv_info, stringResource(R.string.rules_routes_account))
                    }
                }
            }
        }
        if (rules != null) {
            state.categories.firstOrNull { it.id == editCategory }?.let { category ->
                LevikSheet(onDismiss = { editCategory = null }) {
                    Text(category.title.localized(russian), style = MaterialTheme.typography.headlineSmall)
                    if (category.apps.isNotEmpty()) {
                        Text(
                            category.apps.joinToString(", ") { it.localized(russian) },
                            Modifier.padding(top = 8.dp), color = colors.onSurfaceVariant,
                        )
                    }
                    val current = RuleAction.of(rules.categories[category.id])
                    RuleOptions(current, !state.busy, allowDefault = true) { choice ->
                        if (choice != current) onSetCategory(category.id, choice)
                        editCategory = null
                    }
                }
            }
            rules.domains.firstOrNull { it.domain == editDomain }?.let { rule ->
                LevikSheet(onDismiss = { editDomain = null }) {
                    Text(rule.domain, style = MaterialTheme.typography.headlineSmall)
                    val current = RuleAction.of(rule.action)
                    RuleOptions(current, !state.busy) { choice ->
                        if (choice != null && choice != current) onSetDomain(rule.domain, choice)
                        editDomain = null
                    }
                    TextButton(
                        onClick = { onRemoveDomain(rule.domain); editDomain = null },
                        enabled = !state.busy,
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                    ) {
                        Icon(painterResource(R.drawable.lv_trash_2), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(R.string.rules_remove, rule.domain))
                    }
                }
            }
            if (add) LevikSheet(onDismiss = { add = false }) {
                AddSite(!state.busy) { site, action ->
                    onSetDomain(site, action).also { if (it) add = false }
                }
            }
        }
    }
}

@Composable
private fun RulesHeading(text: String) {
    Text(
        text, Modifier.padding(top = 25.dp, bottom = 12.dp), fontWeight = FontWeight.Bold,
        fontSize = 17.sp,
    )
}

@Composable
private fun RulesNote(@DrawableRes icon: Int, note: String) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().padding(start = 5.dp, end = 5.dp, top = 14.dp)) {
        Icon(painterResource(icon), null, Modifier.size(18.dp), tint)
        Spacer(Modifier.width(10.dp))
        Text(note, style = MaterialTheme.typography.bodyMedium, color = tint)
    }
}

@Composable
private fun RulesDivider() = HorizontalDivider(Modifier.padding(start = 64.dp, end = 16.dp))

@Composable
private fun RulesStatus(state: RulesUiState) {
    val error = state.error
    val saved = state.saved
    val text = when {
        error != null -> stringResource(rulesErrorText(error))
        saved != null -> when (saved.action) {
            RuleAction.DIRECT -> stringResource(R.string.rules_saved_direct, saved.domain)
            RuleAction.PROXY -> stringResource(R.string.rules_saved_proxy, saved.domain)
            null -> stringResource(R.string.rules_saved_removed, saved.domain)
        }
        else -> return
    }
    Text(
        text = text,
        color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun actionName(action: RuleAction?) = stringResource(when (action) {
    RuleAction.DIRECT -> R.string.rules_direct
    RuleAction.PROXY -> R.string.rules_proxy
    null -> R.string.rules_default_mode
})

@Composable
private fun RuleOptions(
    action: RuleAction?,
    enabled: Boolean,
    allowDefault: Boolean = false,
    onSelect: (RuleAction?) -> Unit,
) {
    val options = if (allowDefault) listOf(null, RuleAction.PROXY, RuleAction.DIRECT)
    else listOf(RuleAction.PROXY, RuleAction.DIRECT)
    Spacer(Modifier.height(16.dp))
    LevikGroup(Modifier.selectableGroup()) {
        options.forEachIndexed { index, option ->
            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                    .selectable(action == option, enabled, role = Role.RadioButton, onClick = { onSelect(option) })
                    .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(actionName(option), Modifier.weight(1f), fontWeight = FontWeight.Medium)
                RadioButton(selected = option == action, enabled = enabled, onClick = null)
            }
        }
    }
}

@Composable
private fun AddSite(enabled: Boolean, onAdd: (String, RuleAction) -> Boolean) {
    var site by rememberSaveable { mutableStateOf("") }
    var action by rememberSaveable { mutableStateOf(RuleAction.PROXY) }
    var invalid by rememberSaveable { mutableStateOf(false) }
    Text(stringResource(R.string.rules_add_site), style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(14.dp))
    OutlinedTextField(
        value = site,
        onValueChange = { site = it.take(MAX_SITE_INPUT); invalid = false },
        label = { Text(stringResource(R.string.rules_site_label)) },
        placeholder = { Text("example.org") },
        singleLine = true,
        isError = invalid,
        shape = RoundedCornerShape(17.dp),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth(),
    )
    if (invalid) Text(stringResource(R.string.rules_error_invalid_domain), color = MaterialTheme.colorScheme.error)
    RuleOptions(action, enabled) { if (it != null) action = it }
    Spacer(Modifier.height(20.dp))
    Button(
        onClick = { invalid = !onAdd(site, action) },
        enabled = enabled && site.isNotBlank(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
        shape = RoundedCornerShape(18.dp),
    ) { Text(stringResource(R.string.rules_add)) }
}

/** A link opened from another app never changes account rules until the user picks a route. */
@Composable
internal fun SharedSiteDialog(
    site: String,
    busy: Boolean,
    error: String?,
    onChoose: (RuleAction) -> Unit,
    onDismiss: () -> Unit,
) {
    LevikSheet(onDismiss = onDismiss) {
        Text(stringResource(R.string.rules_shared_title, site), style = MaterialTheme.typography.headlineSmall)
        Text(
            stringResource(R.string.rules_shared_body), Modifier.padding(top = 10.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (error != null) {
            Text(
                stringResource(rulesErrorText(error)), color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        RuleOptions(null, !busy) { if (it != null) onChoose(it) }
        TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.rules_cancel)) }
    }
}

@StringRes
internal fun rulesErrorText(code: String): Int = when (code) {
    RulesController.INVALID_DOMAIN -> R.string.rules_error_invalid_domain
    "too_many_rules" -> R.string.rules_error_too_many
    "rate_limited" -> R.string.rules_error_rate_limited
    RulesController.ACCOUNT_REQUIRED -> R.string.rules_error_account
    RulesController.NETWORK -> R.string.rules_error_network
    else -> R.string.rules_error_unknown
}

private const val MAX_SITE_INPUT = 300
