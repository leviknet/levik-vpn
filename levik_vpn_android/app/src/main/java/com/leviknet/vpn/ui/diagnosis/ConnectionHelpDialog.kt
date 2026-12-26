package com.leviknet.vpn.ui.diagnosis

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.R
import com.leviknet.vpn.core.network.DiagnosticReport
import com.leviknet.vpn.core.network.RepairSite
import com.leviknet.vpn.core.network.ServiceResult
import com.leviknet.vpn.core.network.diagnosticHost
import com.leviknet.vpn.core.network.ruleForDiagnostic
import com.leviknet.vpn.core.network.serviceResult
import com.leviknet.vpn.core.network.serviceRouteId
import com.leviknet.vpn.core.platform.CabinetTarget
import com.leviknet.vpn.core.platform.Verdict
import com.leviknet.vpn.core.platform.VerdictAction
import com.leviknet.vpn.data.RoutingPreset
import com.leviknet.vpn.data.SplitTunnelMode
import com.leviknet.vpn.ui.AppTab
import com.leviknet.vpn.ui.AppUiState
import com.leviknet.vpn.ui.AppViewModel
import com.leviknet.vpn.ui.LevikGroup
import com.leviknet.vpn.ui.LevikHeader
import com.leviknet.vpn.ui.LevikRow
import com.leviknet.vpn.vpn.EffectiveRoutingProfile
import com.leviknet.vpn.vpn.InternetCheck
import com.leviknet.vpn.vpn.RepairState
import com.leviknet.vpn.vpn.ServiceRouteRule
import com.leviknet.vpn.vpn.TunnelEngineKind
import com.leviknet.vpn.vpn.VpnConnectionState
import com.leviknet.vpn.vpn.connectionCheck
import com.leviknet.vpn.vpn.localizedCountryName
import java.net.URI

@Composable
internal fun ConnectionHelpDialog(state: AppUiState, model: AppViewModel) {
    val report = state.diagnosticReport
    var preview by remember(report) { mutableStateOf<String?>(null) }
    var selected by remember(report) { mutableStateOf<String?>(null) }
    var focusedResult by remember(report) { mutableStateOf<ServiceResult?>(null) }
    val note = state.supportNoteUrl
    val trial by model.siteRepair.progress.collectAsStateWithLifecycle()
    fun close() {
        when {
            trial.step == SiteStep.RETRY -> model.dismissDiagnostics()
            trial.step != SiteStep.IDLE -> model.siteRepair.cancel()
            note != null -> model.clearSupportNoteUrl()
            preview != null && !state.isSharingNote -> preview = null
            !state.isSharingNote -> model.dismissDiagnostics()
        }
    }
    val canClose = !state.isSharingNote && trial.step != SiteStep.RESTORING
    val isReport = report != null && trial.step == SiteStep.IDLE && note == null && preview == null
    val title = when {
        note != null -> R.string.support_note_title
        preview != null -> R.string.diagnostics_report_title
        trial.step != SiteStep.IDLE -> R.string.internet_help
        else -> R.string.diagnostics_title
    }
    Dialog(
        onDismissRequest = { if (canClose) close() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                val scroll = key(report, note != null, preview != null, trial.step) { rememberScrollState() }
                Column(
                    Modifier.widthIn(max = 680.dp).fillMaxSize().verticalScroll(scroll)
                        .padding(horizontal = 20.dp).padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LevikHeader(stringResource(title), onBack = if (canClose) ::close else null) {
                        if (isReport && state.vpn.repair != RepairState.TESTING) {
                            IconButton(onClick = model::runDiagnostics, enabled = !state.runningDiagnostics) {
                                Icon(painterResource(R.drawable.lv_refresh_cw), stringResource(R.string.internet_retry))
                            }
                        }
                    }
                    when {
                        trial.step != SiteStep.IDLE -> {
                            SiteTrialPanel(trial, model)
                            TextButton(onClick = ::close, enabled = canClose, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(when (trial.step) {
                                    SiteStep.CONFIRM, SiteStep.APPLYING, SiteStep.VERIFYING -> R.string.cancel
                                    SiteStep.ANSWERED -> R.string.site_undo
                                    else -> R.string.close
                                }))
                            }
                        }
                        note != null -> NoteActions(note, model)
                        state.helpRequested && report == null && !state.runningDiagnostics -> {
                            Text(stringResource(R.string.diagnostics_description))
                            Button(
                                onClick = model::runDiagnostics,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
                                shape = RoundedCornerShape(18.dp),
                            ) { Text(stringResource(R.string.internet_check)) }
                            SupportChannels(model)
                        }
                        report == null -> {
                            Column(
                                Modifier.fillMaxWidth().padding(vertical = 56.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                CircularProgressIndicator()
                                Text(stringResource(R.string.check_running), style = MaterialTheme.typography.headlineSmall)
                                Text(stringResource(R.string.diagnostics_running), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        preview != null -> ReportPreview(requireNotNull(preview), state, model)
                        else -> {
                            Summary(state, report, model)
                            SiteChecks(
                                state, report, model, selected, focusedResult,
                                select = { selected = it; focusedResult = null }, update = { focusedResult = it },
                            )
                            Surface(
                                onClick = {
                                    preview = buildString {
                                        append(report.supportSummary())
                                        state.vpn.repair?.let { appendLine("Repair · $it") }
                                        focusedResult?.let { result ->
                                            val label = selected?.takeIf { id -> report.serviceChecks.any { it.id == id } } ?: "website"
                                            appendLine("$label · $result")
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                            ) {
                                Text(
                                    stringResource(R.string.help_review),
                                    Modifier.padding(horizontal = 12.dp, vertical = 16.dp),
                                    textAlign = TextAlign.Center, fontWeight = FontWeight.Bold,
                                )
                            }
                            LocalDetails(report)
                            Text(stringResource(R.string.help_support), fontWeight = FontWeight.Bold)
                            SupportChannels(model)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Summary(state: AppUiState, report: DiagnosticReport, model: AppViewModel) {
    val check = state.vpn.connectionCheck()
    val verdict = state.diagnosisVerdict
    val current = state.account?.subscriptions?.firstOrNull { it.uuid == (state.vpn.subscriptionId ?: state.selectedSubscriptionId) }
    val stale = state.diagnosisStale || report.vpnState != state.vpn.state.name || state.vpn.serverName != report.serverName
    when {
        stale -> DiagnosisSummary(stringResource(R.string.help_stale_result), R.string.check_result_title)
        current?.lteExhausted == true -> {
            DiagnosisSummary(stringResource(if (current.status == "active" && current.tariffId == "multi") R.string.access_regular_only else R.string.help_limited))
            if (BuildConfig.EXTERNAL_PURCHASES_ENABLED) {
                TextButton(onClick = { model.openCabinet(CabinetTarget.SUBSCRIPTIONS) }) {
                    Text(stringResource(R.string.help_subscription))
                }
            }
        }
        state.profile == null || current?.status.equals("expired", ignoreCase = true) -> {
            DiagnosisSummary(stringResource(R.string.help_profile_issue))
            if (BuildConfig.EXTERNAL_PURCHASES_ENABLED) {
                TextButton(onClick = { model.openCabinet(CabinetTarget.SUBSCRIPTIONS) }) {
                    Text(stringResource(R.string.help_subscription))
                }
            }
            TextButton(onClick = { model.dismissDiagnostics(); model.refreshAccount() }) {
                Text(stringResource(R.string.help_retry_profile))
            }
        }
        check == InternetCheck.OFFLINE -> if (verdict?.verdict in listOf(Verdict.NO_NETWORK, Verdict.CAPTIVE_PORTAL)) {
            DiagnosisVerdictCard(requireNotNull(verdict), model::applyDiagnosisAction)
        } else DiagnosisSummary(stringResource(R.string.internet_network_hint))
        check == InternetCheck.BLOCKED -> DiagnosisSummary(stringResource(R.string.internet_blocked))
        verdict?.verdict in listOf(Verdict.ALL_OK, Verdict.ALL_OK_VPN_OFF) &&
            report.serviceChecks.any { serviceResult(it.statusCode) == ServiceResult.REFUSED } ->
            DiagnosisSummary(stringResource(R.string.help_denied_hint))
        verdict?.verdict == Verdict.ALL_OK && check == InternetCheck.CHECKING -> DiagnosisSummary(stringResource(R.string.internet_checking))
        verdict?.verdict == Verdict.ALL_OK && check != InternetCheck.VERIFIED -> DiagnosisSummary(stringResource(R.string.internet_unknown))
        verdict != null -> {
            val safe = if (verdict.action == VerdictAction.BEST_SERVER) verdict.copy(action = VerdictAction.MOBILE_SERVERS) else verdict
            DiagnosisVerdictCard(safe, model::applyDiagnosisAction)
        }
        else -> DiagnosisSummary(stringResource(R.string.check_summary), R.string.check_result_title)
    }
    if (!BuildConfig.IS_PLAY_DISTRIBUTION) {
        ConnectionRepair(state.vpn, state.automaticServer, model::repairConnection) {
            model.dismissDiagnostics()
            model.selectTab(AppTab.SERVERS)
        }
    }
}

@Composable
private fun LocalDetails(report: DiagnosticReport) {
    var details by remember(report) { mutableStateOf(false) }
    TextButton(onClick = { details = !details }) { Text(stringResource(R.string.help_local_detail)) }
    if (details) {
        Text(stringResource(R.string.help_server, report.serverName ?: "—"))
        report.ipInfo?.let {
            Text("IP · ${it.address}")
            Text(stringResource(R.string.help_provider, it.provider ?: "—"))
            Text(stringResource(if (it.isProtected) R.string.diagnostics_ip_protected else R.string.diagnostics_ip_direct))
        }
    }
}

private fun ServiceResult.label() = when (this) {
    ServiceResult.ANSWERED -> R.string.help_ok
    ServiceResult.REFUSED -> R.string.help_refused
    ServiceResult.NO_RESPONSE -> R.string.help_offline
    ServiceResult.UNKNOWN -> R.string.help_unknown
}

@Composable
private fun ServiceCheckRow(id: String, name: String, result: ServiceResult, enabled: Boolean, onCheck: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val icon = when (id) {
        "telegram" -> R.drawable.lv_send
        "youtube" -> R.drawable.lv_play
        "chatgpt" -> R.drawable.lv_message_circle
        "discord" -> R.drawable.lv_messages_square
        "instagram" -> R.drawable.lv_clapperboard
        "notion" -> R.drawable.lv_file_text
        else -> R.drawable.lv_globe
    }
    val tint = when (result) {
        ServiceResult.ANSWERED -> colors.tertiary
        ServiceResult.NO_RESPONSE -> colors.error
        ServiceResult.REFUSED, ServiceResult.UNKNOWN -> colors.onSurfaceVariant
    }
    val action = stringResource(R.string.help_retest)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 320.dp || LocalDensity.current.fontScale > 1.15f
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = action, onClick = onCheck)
                .heightIn(min = 59.dp).padding(horizontal = 17.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(13.dp),
        ) {
            Icon(
                painterResource(icon), null,
                Modifier.size(35.dp).clip(RoundedCornerShape(12.dp))
                    .background(colors.onSurfaceVariant.copy(alpha = 0.1f)).padding(8.dp),
                tint = colors.onSurfaceVariant,
            )
            Column(Modifier.weight(1f)) {
                Text(name, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                if (compact) Text(stringResource(result.label()), fontSize = 14.sp, color = tint)
            }
            if (!compact) {
                Text(stringResource(result.label()), fontSize = 15.sp, color = tint, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun SiteChecks(
    state: AppUiState, report: DiagnosticReport, model: AppViewModel, selected: String?, result: ServiceResult?,
    select: (String?) -> Unit, update: (ServiceResult?) -> Unit,
) {
    val routes by model.activeServiceRoutes.collectAsStateWithLifecycle()
    val receipt by model.serviceRouteReceipt.collectAsStateWithLifecycle()
    val routeState by model.serviceRoutesState.collectAsStateWithLifecycle()
    val exclusions by model.serviceRouteExclusions.collectAsStateWithLifecycle()
    var domain by remember(report) { mutableStateOf("") }
    var target by remember(report) { mutableStateOf<String?>(null) }
    var attempt by remember(report) { mutableIntStateOf(0) }
    var running by remember(report) { mutableStateOf(false) }
    var unresolved by remember(report) { mutableStateOf(false) }
    val site = report.serviceChecks.firstOrNull { it.id == selected }
    val host = site?.let { URI(it.targetUrl).host } ?: target
    val validatedDomain = remember(domain) { diagnosticHost(domain) }
    val invalidDomain = domain.isNotBlank() && validatedDomain == null
    val routeChange = state.vpn.serviceRouteFingerprint
    var awaitingRule by remember(report) { mutableStateOf(false) }
    var ruleChanged by remember(report) { mutableStateOf(false) }
    var previousRules by remember(report) { mutableStateOf<String?>(null) }
    var previousSiteRule by remember(report) { mutableStateOf<ServiceRouteRule?>(null) }
    fun test(id: String?, address: String?) {
        if (id != selected || address != target) ruleChanged = false
        select(id)
        target = address
        unresolved = false
        awaitingRule = false
        attempt++
    }
    val confirmed = receipt?.takeIf { it.state == "applied" && it.fingerprint == routeChange &&
        routes?.fingerprint == it.fingerprint && routes?.revision == it.revision && routeState == "applied" }
    LaunchedEffect(confirmed, routeChange, awaitingRule) {
        val appliedRule = host?.let { routes?.ruleForDiagnostic(it) }
        if (awaitingRule && routeChange != previousRules && routeChange != null &&
            appliedRule != null && appliedRule != previousSiteRule &&
            confirmed?.routes?.any { it.id == appliedRule.id && it.state == "active" } == true &&
            state.vpn.state == VpnConnectionState.CONNECTED) {
            ruleChanged = true
            test(selected, target)
        }
    }
    LaunchedEffect(attempt) {
        if (attempt == 0 || host == null) return@LaunchedEffect
        running = true
        update(null)
        val before = state.vpn
        val observation = model.checkOneSite(selected, host)
        val after = model.state.value.vpn
        update(if (before.ownerGeneration == after.ownerGeneration && before.routeRevision == after.routeRevision && before.serverId == after.serverId &&
            before.state == after.state && routeChange == after.serviceRouteFingerprint) observation else ServiceResult.UNKNOWN)
        running = false
    }
    val colors = MaterialTheme.colorScheme
    val checks = report.serviceChecks
    val primaryServices = listOf("telegram", "youtube", "google", "chatgpt")
    var showAll by remember(report) { mutableStateOf(false) }
    if (checks.isNotEmpty()) {
        Text(stringResource(R.string.check_services), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        val visible = if (showAll) checks else checks.filter {
            it.id in primaryServices || serviceResult(it.statusCode) != ServiceResult.ANSWERED || it.id == selected
        }
        LevikGroup {
            visible.forEachIndexed { index, check ->
                if (index > 0) HorizontalDivider(Modifier.padding(start = 64.dp, end = 16.dp))
                val status = if (selected == check.id && result != null) result else serviceResult(check.statusCode)
                ServiceCheckRow(check.id, check.name, status, !running) { test(check.id, null) }
            }
            if (visible.size < checks.size) {
                TextButton(onClick = { showAll = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.check_more, checks.size))
                }
            }
        }
    }
    Text(
        stringResource(R.string.check_other), Modifier.padding(top = 12.dp), fontSize = 17.sp,
        fontWeight = FontWeight.Bold,
    )
    val focus = LocalFocusManager.current
    fun checkDomain() {
        if (running || validatedDomain == null) return
        focus.clearFocus()
        test(null, validatedDomain)
    }
    val domainLabel = stringResource(R.string.help_custom_domain)
    TextField(
        value = domain, onValueChange = { domain = it.take(253) }, singleLine = true,
        placeholder = { Text("example.org") },
        isError = invalidDomain,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(17.dp)).semantics { contentDescription = domainLabel },
        colors = TextFieldDefaults.colors(
            focusedContainerColor = colors.surfaceVariant,
            unfocusedContainerColor = colors.surfaceVariant,
            focusedIndicatorColor = colors.primary,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { checkDomain() }),
        trailingIcon = {
            IconButton(onClick = ::checkDomain, enabled = !running && validatedDomain != null) {
                Icon(painterResource(R.drawable.lv_arrow_right), stringResource(R.string.help_check_site))
            }
        },
    )
    if (invalidDomain) Text(stringResource(R.string.help_invalid_domain), color = colors.error)
    Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp)) {
        Icon(painterResource(R.drawable.lv_lock_keyhole), null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.check_short_privacy), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
    if (attempt == 0 || host == null) return
    Text(site?.name ?: host, fontWeight = FontWeight.Bold)
    if (running || result == null) {
        Text(stringResource(R.string.help_check_running))
        return
    }
    val outage = selected != null && serviceRouteId(selected) in state.serviceOutages
    if (ruleChanged) Text(stringResource(R.string.help_return_rule))
    Text(stringResource(when {
        result == ServiceResult.ANSWERED -> R.string.help_answer_detail
        result == ServiceResult.REFUSED -> R.string.help_refused_detail
        outage -> R.string.help_outage
        else -> result.label()
    }))
    if (result == ServiceResult.ANSWERED && !unresolved) {
        TextButton(onClick = model::dismissDiagnostics) { Text(stringResource(R.string.help_worked)) }
        TextButton(onClick = { unresolved = true }) { Text(stringResource(R.string.help_unresolved)) }
    }
    if (state.splitTunnelMode != SplitTunnelMode.OFF || exclusions) Text(stringResource(R.string.help_exclusions))
    val supported = !BuildConfig.IS_PLAY_DISTRIBUTION && state.vpn.state == VpnConnectionState.CONNECTED &&
        state.vpn.engine == TunnelEngineKind.XRAY && state.vpn.effectiveRoutingProfile != EffectiveRoutingProfile.LTE &&
        state.routingPreset != RoutingPreset.BLOCKED_ONLY && routeState !in setOf("suspended", "unsupported")
    if (!supported) Text(stringResource(R.string.help_route_unavailable))
    else if (routeState == "pending") Text(stringResource(R.string.help_route_pending))
    else {
        val active = routes?.takeIf { confirmed != null }
        val rule = active?.ruleForDiagnostic(host)
        val applied = confirmed?.routes?.firstOrNull { it.id == rule?.id }
        val appliedTarget = if (applied?.state == "fallback") rule?.fallback else rule?.route
        val country = applied?.exitId?.let { id -> active?.exits?.firstOrNull { it.exitId == id }?.countryCode }
        if (applied?.state == "fallback") Text(stringResource(R.string.help_route_fallback))
        Text(when {
            applied == null -> stringResource(R.string.help_route_default)
            applied.state in setOf("blocked", "unavailable") -> stringResource(R.string.help_route_blocked)
            country != null -> stringResource(R.string.help_route_country, localizedCountryName(country) ?: country)
            appliedTarget?.kind == "direct" -> stringResource(R.string.help_route_direct)
            appliedTarget?.kind == "main" -> stringResource(R.string.help_route_main)
            else -> stringResource(R.string.help_route_default)
        })
        if (!outage && (unresolved || result == ServiceResult.NO_RESPONSE)) {
            val known = RepairSite.from(selected)
            if (known != null && !exclusions && state.splitTunnelMode == SplitTunnelMode.OFF) {
                Button(onClick = {
                    awaitingRule = false
                    model.siteRepair.prepare(known)
                }) { Text(stringResource(R.string.site_find, known.label)) }
            }
            Text(stringResource(R.string.help_route_scope))
            if (awaitingRule) Text(stringResource(R.string.help_route_pending))
            OutlinedButton(onClick = {
                previousRules = routeChange
                previousSiteRule = rule
                awaitingRule = true
                model.openCabinet(CabinetTarget.RULES)
            }) {
                Text(stringResource(R.string.help_rules_external))
            }
        }
    }
    TextButton(onClick = { test(selected, target) }) {
        Text(stringResource(R.string.help_retest))
    }
}

@Composable
private fun SiteTrialPanel(trial: SiteTrial, model: AppViewModel) {
    val controller = model.siteRepair
    val attempt = trial.attempt
    if (attempt != null) {
        val country = localizedCountryName(attempt.country) ?: attempt.country
        Text("${attempt.site.label} · $country", fontWeight = FontWeight.Bold)
    }
    when (trial.step) {
        SiteStep.PREPARING, SiteStep.APPLYING, SiteStep.VERIFYING, SiteStep.RESTORING -> {
            CircularProgressIndicator()
            Text(stringResource(when (trial.step) {
                SiteStep.APPLYING -> R.string.site_applying
                SiteStep.VERIFYING -> R.string.site_verifying
                SiteStep.RESTORING -> R.string.site_restoring
                else -> R.string.help_check_running
            }))
        }
        SiteStep.CONFIRM -> {
            Text(stringResource(R.string.site_confirm))
            Button(onClick = controller::confirm) { Text(stringResource(R.string.site_accept)) }
        }
        SiteStep.ANSWERED -> {
            Text(stringResource(R.string.help_answer_detail))
            Button(onClick = controller::keep) { Text(stringResource(R.string.site_keep)) }
        }
        SiteStep.RETRY -> {
            Text(stringResource(R.string.site_retry))
            Button(onClick = controller::cancel) { Text(stringResource(R.string.site_undo)) }
            TextButton(onClick = controller::keep) { Text(stringResource(R.string.site_forget)) }
            TextButton(onClick = { model.openCabinet(CabinetTarget.RULES) }) { Text(stringResource(R.string.help_rules_external)) }
        }
        SiteStep.RESTORED -> Text(stringResource(R.string.site_restored))
        SiteStep.KEPT -> Text(stringResource(R.string.site_kept))
        SiteStep.UNAVAILABLE, SiteStep.CHANGED -> {
            Text(stringResource(if (trial.step == SiteStep.CHANGED) R.string.site_changed else R.string.help_route_unavailable))
            TextButton(onClick = { model.openCabinet(CabinetTarget.RULES) }) { Text(stringResource(R.string.help_rules_external)) }
        }
        SiteStep.IDLE -> Unit
    }
}

@Composable
private fun SupportChannels(model: AppViewModel) {
    LevikGroup {
        LevikRow(R.drawable.lv_message_circle, stringResource(R.string.help_web_support), model::openWebsiteSupport)
        HorizontalDivider(Modifier.padding(start = 64.dp, end = 16.dp))
        LevikRow(R.drawable.lv_send, stringResource(R.string.diagnostics_send_support), model::openSupport)
    }
}

@Composable
private fun ReportPreview(summary: String, state: AppUiState, model: AppViewModel) {
    var includeLog by remember { mutableStateOf(false) }
    var text by remember(summary, includeLog) { mutableStateOf<String?>(null) }
    LaunchedEffect(summary, includeLog) { text = model.supportPreview(summary, includeLog) }
    Text(stringResource(R.string.help_preview_hint))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = includeLog, enabled = !state.isSharingNote, onCheckedChange = { includeLog = it })
        Text(stringResource(R.string.help_add_log))
    }
    val ready = text ?: return
    LevikGroup {
        Text(ready, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
    }
    if (state.noteCreationFailed) Text(stringResource(R.string.help_note_failed), color = MaterialTheme.colorScheme.error)
    val title = stringResource(R.string.diagnostics_report_title)
    Button(onClick = { model.shareDiagnosticReportAsNote(ready) }, enabled = !state.isSharingNote, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.support_note_export_btn))
    }
    TextButton(onClick = { model.shareText(title, ready) }, enabled = !state.isSharingNote) { Text(stringResource(R.string.diagnostics_share)) }
    SupportChannels(model)
}

@Composable
private fun NoteActions(note: String, model: AppViewModel) {
    val context = LocalContext.current
    val title = stringResource(R.string.support_note_title)
    var copied by remember(note) { mutableStateOf(false) }
    Text(stringResource(R.string.help_note_ready))
    Button(onClick = { copied = copyNote(context, note) }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (copied) R.string.help_copied else R.string.help_copy))
    }
    OutlinedButton(onClick = { model.shareText(title, note) }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.support_note_share))
    }
    SupportChannels(model)
}

private fun copyNote(context: Context, note: String): Boolean {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return false
    val clip = ClipData.newPlainText("Levik", note)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    return runCatching { clipboard.setPrimaryClip(clip) }.isSuccess
}
