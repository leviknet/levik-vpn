package com.leviknet.vpn.ui.diagnosis

import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.core.network.NetworkDiagnostics
import com.leviknet.vpn.core.network.RepairSite
import com.leviknet.vpn.core.network.RepairSnapshot
import com.leviknet.vpn.core.network.ServiceResult
import com.leviknet.vpn.core.network.SiteRepair
import com.leviknet.vpn.core.network.ruleForDiagnostic
import com.leviknet.vpn.core.platform.AppPlatform
import com.leviknet.vpn.data.AppRepository
import com.leviknet.vpn.data.RoutingPreset
import com.leviknet.vpn.data.SessionStatus
import com.leviknet.vpn.data.SplitTunnelMode
import com.leviknet.vpn.ui.AppUiState
import com.leviknet.vpn.vpn.EffectiveRoutingProfile
import com.leviknet.vpn.vpn.RepairState
import com.leviknet.vpn.vpn.TunnelEngineKind
import com.leviknet.vpn.vpn.VpnConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class SiteStep {
    IDLE, PREPARING, CONFIRM, APPLYING, VERIFYING, ANSWERED, RESTORING, RESTORED,
    KEPT, UNAVAILABLE, CHANGED, RETRY,
}

internal data class SiteTrial(val step: SiteStep = SiteStep.IDLE, val attempt: SiteRepair? = null)

internal class SiteRepairController(
    private val repository: AppRepository,
    private val platform: AppPlatform?,
    private val scope: CoroutineScope,
    private val state: () -> AppUiState,
    private val networkId: () -> Long?,
) {
    private val trial = MutableStateFlow(SiteTrial())
    val progress = trial.asStateFlow()
    private var job: Job? = null
    private var cancelRequested = false
    private var originalNetwork: Long? = null
    private var originalSubscription: String? = null

    private fun compatible(): Boolean {
        val ui = state()
        val vpn = ui.vpn
        return !BuildConfig.IS_PLAY_DISTRIBUTION && platform != null && ui.session == SessionStatus.Authenticated &&
            vpn.state == VpnConnectionState.CONNECTED && vpn.mainSelectionCertain && vpn.repair != RepairState.TESTING &&
            vpn.engine == TunnelEngineKind.XRAY && vpn.effectiveRoutingProfile != EffectiveRoutingProfile.LTE &&
            ui.routingPreset != RoutingPreset.BLOCKED_ONLY && ui.splitTunnelMode == SplitTunnelMode.OFF &&
            !repository.serviceRouteExclusions.value && vpn.subscriptionId != null && vpn.subscriptionId == ui.profile?.subscriptionId
    }

    private fun run(step: SiteStep, action: suspend () -> Unit) {
        if (job?.isActive == true || BuildConfig.IS_PLAY_DISTRIBUTION) return
        trial.value = trial.value.copy(step = step)
        job = scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                trial.value = trial.value.copy(step = if (trial.value.attempt == null) SiteStep.UNAVAILABLE else SiteStep.RETRY)
            }
        }
    }

    fun recover() {
        if (trial.value.step != SiteStep.IDLE || BuildConfig.IS_PLAY_DISTRIBUTION) return
        run(SiteStep.PREPARING) {
            val pending = repository.pendingSiteRepair()
            trial.value = if (pending == null) SiteTrial() else SiteTrial(SiteStep.RETRY, pending)
        }
    }

    fun forgetSession() {
        job?.cancel()
        job = null
        trial.value = SiteTrial()
    }

    fun prepare(site: RepairSite) {
        if (trial.value.step != SiteStep.IDLE || !compatible()) return
        cancelRequested = false
        originalNetwork = networkId()
        originalSubscription = state().vpn.subscriptionId
        run(SiteStep.PREPARING) {
            val pending = repository.pendingSiteRepair()
            if (pending != null) {
                trial.value = SiteTrial(SiteStep.RETRY, pending)
                return@run
            }
            val (owner, device) = repository.siteRepairOwner()
            val plan = plan(repository.siteRoutes(owner), owner, device, site)
            trial.value = if (plan == null) SiteTrial(SiteStep.UNAVAILABLE) else SiteTrial(SiteStep.CONFIRM, plan)
        }
    }

    private fun plan(view: RepairSnapshot, owner: String, device: String, site: RepairSite): SiteRepair? {
        val ui = state()
        if (!compatible() || originalNetwork == null || networkId() != originalNetwork ||
            originalSubscription != ui.vpn.subscriptionId || site.serviceId in ui.serviceOutages) return null
        val profile = repository.activeServiceRoutes.value ?: return null
        val last = repository.serviceRouteReceipt.value ?: return null
        if (last.state != "applied" || last.revision != view.revision || profile.revision != view.revision ||
            profile.fingerprint != last.fingerprint || profile.rules.isNotEmpty() && profile.fingerprint != ui.vpn.serviceRouteFingerprint) return null
        val rule = profile.ruleForDiagnostic(site.checkHost)
        if (rule?.source == "domain" || profile.rules.any { r -> r.domains.any { it.startsWith("regexp:") } }) return null
        val currentExit = last.routes.firstOrNull { it.id == rule?.id }?.exitId
        val oldCountry = profile.exits.firstOrNull { it.exitId == currentExit }?.countryCode ?: ui.vpn.serverCountryCode
        val countries = profile.exits.filter {
            it.state == "enabled" && it.role == "ordinary" && it.countryCode != oldCountry
        }.map { it.countryCode }.toSet()
        return view.plan(site, owner, device, countries)
    }

    fun confirm() {
        val initial = trial.value.takeIf { it.step == SiteStep.CONFIRM }?.attempt ?: return
        run(SiteStep.APPLYING) {
            val fresh = repository.siteRoutes(initial.owner)
            if (cancelRequested || plan(fresh, initial.owner, initial.device, initial.site)?.copy(key = initial.key) != initial) {
                trial.value = SiteTrial(if (cancelRequested) SiteStep.IDLE else SiteStep.CHANGED)
                return@run
            }
            repository.rememberSiteRepair(initial.owner, initial)
            if (cancelRequested || !compatible() || networkId() != originalNetwork) {
                finish(initial, SiteStep.IDLE)
                return@run
            }
            val saved = repository.siteRoutes(initial.owner, initial.applyBody())
            val applied = saved.confirm(initial)
            if (applied == null) {
                finish(initial, SiteStep.CHANGED)
                return@run
            }
            trial.value = SiteTrial(SiteStep.VERIFYING, applied)
            repository.rememberSiteRepair(applied.owner, applied)
            val success = try {
                withTimeoutOrNull(35_000) { verify(applied) } == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (success && !cancelRequested) trial.value = SiteTrial(SiteStep.ANSWERED, applied)
            else restore(applied)
        }
    }

    private suspend fun verify(attempt: SiteRepair): Boolean {
        // The live event normally arrives first. One explicit refresh covers a dormant stream.
        repeat(12) { index ->
            delay(1_500)
            val before = state().vpn
            if (cancelRequested || before.state == VpnConnectionState.DISCONNECTED || networkId() != originalNetwork) return false
            if (index == 1 && (repository.serviceRouteReceipt.value?.revision ?: -1) <= attempt.revision &&
                before.state == VpnConnectionState.CONNECTED && before.subscriptionId == originalSubscription) platform?.applyServiceRoutes()
            val active = repository.activeServiceRoutes.value ?: return@repeat
            val receipt = repository.serviceRouteReceipt.value ?: return@repeat
            if (receipt.revision <= attempt.revision || receipt.fingerprint != before.serviceRouteFingerprint ||
                active.fingerprint != receipt.fingerprint || active.revision != receipt.revision) return@repeat
            if (receipt.state != "applied" || !compatible()) return false
            val rule = active.ruleForDiagnostic(attempt.site.checkHost)
            if (rule == null || rule.id != attempt.ruleId || before.subscriptionId != originalSubscription) return false
            val actual = receipt.routes.singleOrNull { it.id == rule.id && it.state == "active" } ?: return false
            if (active.exits.none { it.exitId == actual.exitId && it.countryCode == attempt.country && it.state == "enabled" }) return false
            val live = repository.siteRoutes(attempt.owner)
            if (live.matches(attempt) == null) return false
            if (live.revision != receipt.revision || !live.ready(attempt)) return@repeat
            if (cancelRequested) return false
            val response = NetworkDiagnostics.repeatCheck(attempt.site.checkId)
            val after = state().vpn
            return response == ServiceResult.ANSWERED && after.ownerGeneration == before.ownerGeneration &&
                after.routeRevision == before.routeRevision && after.serviceRouteFingerprint == receipt.fingerprint &&
                networkId() == originalNetwork && repository.serviceRouteReceipt.value == receipt && compatible()
        }
        return false
    }

    private suspend fun restore(attempt: SiteRepair) {
        trial.value = SiteTrial(SiteStep.RESTORING, attempt)
        val fresh = repository.siteRoutes(attempt.owner)
        if (fresh.restored(attempt)) {
            finish(attempt, SiteStep.RESTORED)
            return
        }
        // A lost write response is never proof of ownership. Repeating the exact operation
        // after revision advanced can confirm its key, but cannot create another rule.
        val known = if (attempt.ruleId == null && fresh.confirm(attempt) != null)
            repository.siteRoutes(attempt.owner, attempt.applyBody()).confirm(attempt) else attempt
        val body = known?.undoBody(fresh)
        if (body == null) {
            finish(attempt, SiteStep.CHANGED)
            return
        }
        val restored = repository.siteRoutes(attempt.owner, body)
        if (!restored.restored(attempt)) {
            finish(attempt, SiteStep.CHANGED)
            return
        }
        finish(attempt, SiteStep.RESTORED)
    }

    private suspend fun finish(attempt: SiteRepair, step: SiteStep) {
        repository.rememberSiteRepair(attempt.owner, null)
        trial.value = SiteTrial(step)
    }

    fun keep() {
        val current = trial.value
        val attempt = current.attempt ?: return
        if (current.step != SiteStep.ANSWERED && current.step != SiteStep.RETRY) return
        run(SiteStep.RESTORING) { finish(attempt, if (current.step == SiteStep.RETRY) SiteStep.IDLE else SiteStep.KEPT) }
    }

    fun cancel() {
        val current = trial.value
        when (current.step) {
            SiteStep.APPLYING, SiteStep.VERIFYING -> cancelRequested = true
            SiteStep.ANSWERED, SiteStep.RETRY -> current.attempt?.let { attempt -> run(SiteStep.RESTORING) { restore(attempt) } }
            SiteStep.RESTORING -> Unit
            else -> {
                job?.cancel()
                trial.value = SiteTrial()
            }
        }
    }
}
