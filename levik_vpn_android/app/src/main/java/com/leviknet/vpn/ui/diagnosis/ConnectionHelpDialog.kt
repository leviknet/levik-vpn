package com.leviknet.vpn.ui.diagnosis

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
import com.leviknet.vpn.data.SplitTunnelMode
import com.leviknet.vpn.data.RoutingPreset
import com.leviknet.vpn.ui.AppTab
import com.leviknet.vpn.ui.AppUiState
import com.leviknet.vpn.ui.AppViewModel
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
    AlertDialog(
        onDismissRequest = ::close,
        title = { Text(stringResource(if (note != null) R.string.support_note_title else R.string.diagnostics_report_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(key(report, note != null, preview != null) { rememberScrollState() }),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    trial.step != SiteStep.IDLE -> SiteTrialPanel(trial, model)
                    note != null -> NoteActions(note, model)
                    state.helpRequested && report == null && !state.runningDiagnostics -> {
                        Text(stringResource(R.string.diagnostics_description))
                        Button(onClick = model::runDiagnostics) { Text(stringResource(R.string.internet_check)) }
                        SupportChannels(model)
                    }
                    report == null -> {
                        CircularProgressIndicator()
                        Text(stringResource(R.string.diagnostics_running))
                    }
                    preview != null -> ReportPreview(requireNotNull(preview), state, model)
                    else -> {
                        Summary(state, report, model)
                        HorizontalDivider()
                        SiteChecks(state, report, model, selected, focusedResult,
                            select = { selected = it; focusedResult = null }, update = { focusedResult = it })
                        HorizontalDivider()
                        Text(stringResource(R.string.help_support), fontWeight = FontWeight.Bold)
                        OutlinedButton(onClick = {
                            preview = buildString {
                                append(report.supportSummary())
                                state.vpn.repair?.let { appendLine("Repair · $it") }
                                focusedResult?.let { result ->
                                    val label = selected?.takeIf { id -> report.serviceChecks.any { it.id == id } } ?: "website"
                                    appendLine("$label · $result")
                                }
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.help_review)) }
                        SupportChannels(model)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::close, enabled = !state.isSharingNote && trial.step != SiteStep.RESTORING) {
                Text(stringResource(when (trial.step) {
                    SiteStep.CONFIRM, SiteStep.APPLYING, SiteStep.VERIFYING -> R.string.cancel
                    SiteStep.ANSWERED -> R.string.site_undo
                    else -> R.string.close
                }))
            }
        },
    )
}

@Composable
private fun Summary(state: AppUiState, report: DiagnosticReport, model: AppViewModel) {
    val check = state.vpn.connectionCheck()
    val verdict = state.diagnosisVerdict
    val current = state.account?.subscriptions?.firstOrNull { it.uuid == (state.vpn.subscriptionId ?: state.selectedSubscriptionId) }
    val stale = state.diagnosisStale || report.vpnState != state.vpn.state.name || state.vpn.serverName != report.serverName
    when {
        stale -> Text(stringResource(R.string.help_stale_result))
        current?.lteExhausted == true -> {
            Text(stringResource(if (current.status == "active" && current.tariffId == "multi") R.string.access_regular_only else R.string.help_limited))
            if (BuildConfig.EXTERNAL_PURCHASES_ENABLED) {
                TextButton(onClick = { model.openCabinet(CabinetTarget.SUBSCRIPTIONS) }) {
                    Text(stringResource(R.string.help_subscription))
                }
            }
        }
        state.profile == null || current?.status.equals("expired", ignoreCase = true) -> {
            Text(stringResource(R.string.help_profile_issue))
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
        } else Text(stringResource(R.string.internet_network_hint))
        check == InternetCheck.BLOCKED -> Text(stringResource(R.string.internet_blocked))
        verdict?.verdict in listOf(Verdict.ALL_OK, Verdict.ALL_OK_VPN_OFF) &&
            report.serviceChecks.any { serviceResult(it.statusCode) == ServiceResult.REFUSED } ->
            Text(stringResource(R.string.help_denied_hint))
        verdict?.verdict == Verdict.ALL_OK && check != InternetCheck.VERIFIED -> Text(stringResource(R.string.internet_unknown))
        verdict != null -> {
            val safe = if (verdict.action == VerdictAction.BEST_SERVER) verdict.copy(action = VerdictAction.MOBILE_SERVERS) else verdict
            DiagnosisVerdictCard(safe, model::applyDiagnosisAction)
        }
    }
    if (!BuildConfig.IS_PLAY_DISTRIBUTION) {
        ConnectionRepair(state.vpn, state.automaticServer, model::repairConnection) {
            model.dismissDiagnostics()
            model.selectTab(AppTab.SERVERS)
        }
    }
    if (state.vpn.repair != RepairState.TESTING) {
        TextButton(onClick = model::runDiagnostics) { Text(stringResource(R.string.internet_retry)) }
    }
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
    Text(stringResource(R.string.help_check_service), fontWeight = FontWeight.Bold)
    Text(stringResource(R.string.help_check_service_intro))
    for (check in report.serviceChecks) {
        TextButton(
            onClick = { test(check.id, null) },
            modifier = Modifier.fillMaxWidth(),
            enabled = !running,
        ) {
            Text(check.name, modifier = Modifier.weight(1f))
            Text(stringResource(serviceResult(check.statusCode).label()))
        }
    }
    OutlinedTextField(
        value = domain, onValueChange = { domain = it.take(253) }, singleLine = true,
        label = { Text(stringResource(R.string.help_custom_domain)) },
        isError = invalidDomain, modifier = Modifier.fillMaxWidth(),
    )
    if (invalidDomain) Text(stringResource(R.string.help_invalid_domain), color = MaterialTheme.colorScheme.error)
    Text(stringResource(R.string.help_custom_private), style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { validatedDomain?.let { test(null, it) } }, enabled = !running && validatedDomain != null) {
        Text(stringResource(R.string.help_check_site))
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
    OutlinedButton(onClick = model::openWebsiteSupport, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.help_web_support))
    }
    TextButton(onClick = model::openSupport, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.diagnostics_send_support))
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
    Text(ready, modifier = Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall)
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
