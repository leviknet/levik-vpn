package com.leviknet.vpn.corehost

import com.leviknet.vpn.core.telemetry.CoreUpdateObservation
import com.leviknet.vpn.vpn.LocalProxyEndpoint
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

/**
 * Main-process controller implementing [CoreHostClient] across all registered Direct core modules
 * (`tsubasa` enabled by feature flag; `tuic` & `trusttunnel` disabled by default per Section 7).
 */
class CoreHostController(
    private val featureConfig: CoreHostFeatureConfig,
    private val store: CoreStore,
    private val slotPool: CoreProcessSlotPool,
    private val preferences: CoreUpdatePreferenceStore,
    private val journals: Map<CoreModuleId, CoreLaunchJournal>,
    private val selectors: Map<CoreModuleId, CoreVersionSelector>,
    private val updateEngines: Map<CoreModuleId, CoreUpdateEngine> = emptyMap(),
    private val builtInNativeLibraryDir: File? = null,
    private val apkVersionCode: Int,
    private val apiLevel: Int,
    private val abi: String,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onPolicyChange: (Boolean, Boolean, Boolean) -> Unit = { _, _, _ -> },
    private val onWorkScheduleChange: (enabled: Boolean) -> Unit = {},
    private val onHintSchedule: (CoreModuleId, Long) -> Unit = { _, _ -> },
    private val onUpdate: (CoreUpdateObservation) -> Unit = {},
) : CoreHostClient {

    @Volatile
    private var remoteCoreUpdatesEnabled: Boolean = featureConfig.remoteCoreUpdatesEnabled

    @Volatile
    private var adapters = featureConfig

    override fun setOptionalCoreModules(tuic: Boolean, trustTunnel: Boolean) {
        // Brand distributions have no Direct module channel.
        if (!featureConfig.tsubasaHostEnabled) return
        adapters = featureConfig.copy(tuicDynamicHostEnabled = tuic, trustTunnelDynamicHostEnabled = trustTunnel)
        onPolicyChange(remoteCoreUpdatesEnabled, tuic, trustTunnel)
        refreshAllStatuses()
    }

    private val statusFlows = ConcurrentHashMap<CoreModuleId, MutableStateFlow<CoreModuleStatus>>()
    private val idleReapJobs = ConcurrentHashMap<CoreProcessSlotId, Job>()
    private val retireEpoch = AtomicLong(0L)
    @Volatile
    private var lastUpdate: CoreUpdateObservation? = null

    private fun report(moduleId: CoreModuleId, status: String, reason: String? = null) {
        if (moduleId != CoreModuleId.TSUBASA) return
        val observation = CoreUpdateObservation(status, reason, journals[moduleId]?.snapshot()?.maxAcceptedReleaseNumber)
        if (observation == lastUpdate) return
        lastUpdate = observation
        runCatching { onUpdate(observation) }
    }

    private fun reportOutcome(moduleId: CoreModuleId, result: CoreSyncOutcome) {
        when (result) {
            CoreSyncOutcome.Disabled -> report(moduleId, "disabled", disabledReason(moduleId))
            CoreSyncOutcome.SkippedNetworkPolicy -> report(moduleId, "deferred", "network_policy")
            is CoreSyncOutcome.UpToDate -> if (result.outsideRollout) {
                report(moduleId, "deferred", "outside_rollout")
            } else {
                report(moduleId, "current")
            }
            is CoreSyncOutcome.StagedAndProbed -> {
                if (journals[moduleId]?.snapshot()?.stagedCandidate?.stage == CandidateStage.TRIAL) {
                    report(moduleId, "trial", "awaiting_verification")
                } else {
                    report(moduleId, "probed", "awaiting_connection")
                }
            }
            is CoreSyncOutcome.StagedProbeDeferred -> report(moduleId, "deferred", "probe_deferred")
            is CoreSyncOutcome.ProbeRejected -> report(moduleId, "failed", "probe_failed")
            is CoreSyncOutcome.Failed -> report(moduleId, "failed", when (result.reason) {
                "incompatible_apk", "unsupported_host_api", "unsupported_min_api" -> "incompatible_with_apk"
                "artifact_denied" -> "denied_by_policy"
                else -> if (result.cause is CoreVerificationException && result.reason != "unsupported_abi") {
                    "verification_failed"
                } else {
                    result.reason
                }
            })
        }
    }

    internal fun reportWorkerFailure() = report(CoreModuleId.TSUBASA, "failed", "worker_failed")

    private fun disabledReason(moduleId: CoreModuleId): String? = when {
        !preferences.backgroundDownloadsEnabled -> "user_disabled"
        !remoteCoreUpdatesEnabled || !adapters.adapterFor(moduleId).enabledByFeatureFlag -> "remote_disabled"
        moduleId !in updateEngines -> "missing_keys"
        else -> null
    }

    init {
        CoreModuleId.entries.forEach { moduleId ->
            journals[moduleId]?.let { journal ->
                journal.recoverOnStartup(nowMs())
                journal.refilterForApk(apkVersionCode, apiLevel, abi)
            }
            statusFlows[moduleId] = MutableStateFlow(computeStatus(moduleId))
        }
        onWorkScheduleChange(remoteCoreUpdatesEnabled && preferences.backgroundDownloadsEnabled)
    }

    override fun capabilities(moduleId: CoreModuleId): CoreModuleCapabilities {
        val adapter = adapters.adapterFor(moduleId)
        val selector = selectors[moduleId]
            ?: return CoreModuleCapabilities(
                moduleId = moduleId,
                enabled = false,
                hostApiVersion = adapter.hostApiVersion,
                supportedConfigSchemas = adapter.supportedConfigSchemas,
                workingGenerations = emptySet(),
                fallbackGenerations = emptySet(),
                advertisedGenerations = emptyList(),
                capabilities = emptySet(),
                hasRunnableModule = false,
                activeModuleSha256 = null,
                stagedCandidateSha256 = null,
                stagedCandidateGenerations = emptySet(),
            )
        return selector.computeCapabilities(adapter)
    }

    override fun isModuleSupported(moduleId: CoreModuleId): Boolean =
        capabilities(moduleId).hasRunnableModule

    override fun supportsEndpoint(
        moduleId: CoreModuleId,
        generation: String,
        requiredCapabilities: Set<String>,
    ): Boolean {
        val adapter = adapters.adapterFor(moduleId)
        if (!adapter.enabledByFeatureFlag) return false
        val selector = selectors[moduleId] ?: return false
        return selector.allEligibleModules().any { entry ->
            entry.supportsEndpoint(generation, requiredCapabilities)
        }
    }

    override fun isModuleHashDenied(moduleId: CoreModuleId, sha256: String): Boolean {
        val normalized = sha256.trim().lowercase()
        if (!CoreHostValidation.SHA256_REGEX.matches(normalized)) return false
        return journals[moduleId]?.snapshot()?.deniedHashes?.contains(normalized) == true
    }

    override suspend fun startSession(request: CoreSessionRequest): CoreSessionHandle {
        val adapter = adapters.adapterFor(request.moduleId)
        if (!adapter.enabledByFeatureFlag) {
            throw CoreHostException("module_disabled", "Core module ${request.moduleId.wireId} is disabled")
        }
        CoreConfigBoundaryValidator.validateForModule(
            moduleId = request.moduleId,
            configSchema = request.configSchema,
            configJson = request.configJson,
        )
        val selector = selectors[request.moduleId]
            ?: throw CoreHostException("module_unavailable", "No selector configured for ${request.moduleId.wireId}")

        val attemptedHashes = linkedSetOf<String>()
        var isFallbackRetry = false
        var priorFailureReason = CoreFallbackReason.NONE

        while (true) {
            val plan = selector.selectForSession(
                attemptId = request.attemptId,
                serverGeneration = request.serverGeneration,
                requiredCapabilities = request.requiredCapabilities,
                excludeHashes = attemptedHashes,
                isFallbackRetry = isFallbackRetry,
                priorFailureReason = priorFailureReason,
            ) ?: throw CoreHostException(
                code = if (priorFailureReason == CoreFallbackReason.DENIED_BY_POLICY ||
                    selector.isDeniedOut(request.serverGeneration, request.requiredCapabilities)
                ) {
                    "module_denied"
                } else {
                    "module_unavailable"
                },
                message = "No compatible non-denied ${request.moduleId.wireId} module available",
            )

            attemptedHashes += plan.entry.sha256
            val sessionId = "${request.moduleId.wireId}-${UUID.randomUUID()}"

            try {
                val handle = launchSelectedPlan(sessionId, request, plan, selector)
                publishStatus(request.moduleId)
                if (plan.isCandidateTrial) report(request.moduleId, "trial", "awaiting_verification")
                if (plan.usedFallback) report(request.moduleId, "fallback", plan.fallbackReason.code)
                return handle
            } catch (error: CoreHostException) {
                val (category, reason) = CoreVersionSelector.classifyErrorCode(error.code)
                val effectiveCategory = if (plan.isCandidateTrial && error.code in CANDIDATE_STARTUP_DEFECT_CODES) {
                    SessionFailureCategory.MODULE_DEFECT
                } else {
                    category
                }
                val effectiveReason = if (reason != CoreFallbackReason.NONE) {
                    reason
                } else if (effectiveCategory == SessionFailureCategory.MODULE_DEFECT) {
                    CoreFallbackReason.CRASHED
                } else {
                    CoreFallbackReason.NONE
                }
                selector.recordFailure(
                    sessionId = sessionId,
                    sha256 = plan.entry.sha256,
                    isCandidate = plan.isCandidateTrial,
                    category = effectiveCategory,
                    reason = effectiveReason,
                )
                publishStatus(request.moduleId)

                // At most ONE automatic fallback per connect attempt, only for module/load/candidate failures.
                val shouldFallback = !isFallbackRetry &&
                    effectiveCategory == SessionFailureCategory.MODULE_DEFECT &&
                    selector.canFallbackForAttempt(request.attemptId)
                if (!shouldFallback) {
                    if (effectiveCategory == SessionFailureCategory.MODULE_DEFECT) {
                        report(request.moduleId, "failed", effectiveReason.code)
                    } else if (plan.isCandidateTrial) {
                        report(request.moduleId, "probed", "awaiting_connection")
                    }
                    throw error
                }
                isFallbackRetry = true
                priorFailureReason = effectiveReason
            }
        }
    }

    private suspend fun launchSelectedPlan(
        sessionId: String,
        request: CoreSessionRequest,
        plan: SelectedModulePlan,
        selector: CoreVersionSelector,
    ): CoreSessionHandle {
        val entry = plan.entry
        val verifiedFile = try {
            store.verifyBeforeLoad(entry, builtInNativeLibraryDir)
        } catch (error: CoreStoreException) {
            val code = when (error.kind) {
                CoreStoreErrorKind.PERMISSION_ERROR -> "core_permission_error"
                CoreStoreErrorKind.ELF_INVALID -> "core_abi_mismatch"
                else -> "core_tamper_detected"
            }
            throw CoreHostException(code, "Pre-load verification failed: ${error.message}", error)
        }

        store.pinHash(entry.sha256)
        selector.recordLaunchBegin(
            sessionId = sessionId,
            entry = entry,
            isCandidate = plan.isCandidateTrial,
            phase = LaunchPhase.START,
            assignmentId = request.assignmentId,
        )

        var slotConnection: CoreHostSlotConnection? = null
        val activeSessionClosed = AtomicBoolean(false)

        try {
            slotConnection = slotPool.acquireSlotForSession(
                moduleId = request.moduleId,
                mode = request.mode,
                targetSha256 = entry.sha256,
                sessionId = sessionId,
            )
            idleReapJobs.remove(slotConnection.slotId)?.cancel()

            val handleRef = arrayOfNulls<ManagedCoreSessionHandle>(1)
            val startOutcome = slotConnection.startSession(
                sessionId = sessionId,
                moduleId = request.moduleId,
                libraryPath = verifiedFile.absolutePath,
                expectedSha256 = entry.sha256,
                hostApiVersion = CoreHostValidation.HOST_API_V1,
                configSchema = request.configSchema,
                configJson = request.configJson,
                primaryTransport = request.primaryTransport,
                alternatePath = request.alternatePath.takeIf { request.moduleId == CoreModuleId.TSUBASA },
                protectAndBind = { fd ->
                    if (activeSessionClosed.get()) false else request.protectAndBind(fd)
                },
                onTerminalFailure = { errorCode ->
                    if (activeSessionClosed.compareAndSet(false, true)) {
                        handleRef[0]?.handleUnexpectedTerminalFailure(errorCode)
                        request.onTerminalFailure(errorCode)
                    }
                },
            )

            selector.clearInFlightLaunch(sessionId)
            slotPool.markSlotLoaded(slotConnection.slotId, entry.sha256)

            val managed = ManagedCoreSessionHandle(
                sessionId = sessionId,
                attemptId = request.attemptId,
                moduleId = request.moduleId,
                entry = entry,
                moduleBuild = startOutcome.moduleBuild.ifBlank { entry.levikBuild },
                runtimeBuild = startOutcome.moduleBuild.takeIf { it.isNotBlank() },
                moduleVersion = startOutcome.upstreamVersion.ifBlank { entry.upstreamVersion },
                abi = abi,
                isCandidateTrial = plan.isCandidateTrial,
                usedFallback = plan.usedFallback,
                fallbackReason = plan.fallbackReason,
                proxyEndpoint = startOutcome.proxyEndpoint,
                slotConnection = slotConnection,
                selector = selector,
                closedFlag = activeSessionClosed,
            )
            handleRef[0] = managed

            // Cleanly retire any idle slot (older SHA or duplicate standby) now that the new session is active.
            scope.launch {
                slotPool.retireIdleSlotsExcept(request.moduleId, keepSlotId = slotConnection.slotId)
            }
            return managed
        } catch (error: CancellationException) {
            activeSessionClosed.set(true)
            selector.recordVoluntaryStop(sessionId, entry.sha256, plan.isCandidateTrial)
            withContext(NonCancellable) {
                slotConnection?.let { conn ->
                    runCatching { conn.stopSession(sessionId) }
                    val toShutdown = slotPool.releaseSlot(
                        slotId = conn.slotId,
                        sessionId = sessionId,
                        loadedSha256 = conn.loadedModuleSha256,
                        keepWarm = false,
                    )
                    runCatching { (toShutdown ?: conn).shutdownAndAwaitExit() }
                }
            }
            store.unpinHash(entry.sha256)
            publishStatus(request.moduleId)
            throw error
        } catch (error: Throwable) {
            activeSessionClosed.set(true)
            slotConnection?.let { conn ->
                val toShutdown = slotPool.releaseSlot(
                    slotId = conn.slotId,
                    sessionId = sessionId,
                    loadedSha256 = conn.loadedModuleSha256,
                    keepWarm = false,
                )
                runCatching { (toShutdown ?: conn).shutdownAndAwaitExit() }
            }
            store.unpinHash(entry.sha256)
            if (error is CoreHostException) throw error
            throw CoreHostException("core_start_crashed", "Failed to start core session", error)
        }
    }

    override fun observeStatus(moduleId: CoreModuleId): StateFlow<CoreModuleStatus> =
        statusFlows.computeIfAbsent(moduleId) { MutableStateFlow(computeStatus(moduleId)) }.asStateFlow()

    override fun currentStatus(moduleId: CoreModuleId): CoreModuleStatus = computeStatus(moduleId)

    override fun setBackgroundDownloadsEnabled(enabled: Boolean) {
        val changed = preferences.backgroundDownloadsEnabled != enabled
        preferences.backgroundDownloadsEnabled = enabled
        refreshAllStatuses()
        onWorkScheduleChange(remoteCoreUpdatesEnabled && enabled)
        if (changed) scheduleInitialCheck()
    }

    override fun isBackgroundDownloadsEnabled(): Boolean = preferences.backgroundDownloadsEnabled

    override fun setUnmeteredOnly(unmeteredOnly: Boolean) {
        if (preferences.unmeteredOnly == unmeteredOnly) return
        preferences.unmeteredOnly = unmeteredOnly
        refreshAllStatuses()
        onWorkScheduleChange(remoteCoreUpdatesEnabled && preferences.backgroundDownloadsEnabled)
        scheduleInitialCheck()
    }

    override fun isUnmeteredOnly(): Boolean = preferences.unmeteredOnly

    override fun setRemoteCoreUpdatesEnabled(enabled: Boolean) {
        val wasEnabled = remoteCoreUpdatesEnabled
        remoteCoreUpdatesEnabled = featureConfig.tsubasaHostEnabled && enabled
        onPolicyChange(remoteCoreUpdatesEnabled, adapters.tuicDynamicHostEnabled, adapters.trustTunnelDynamicHostEnabled)
        if (remoteCoreUpdatesEnabled != wasEnabled) {
            onWorkScheduleChange(remoteCoreUpdatesEnabled && preferences.backgroundDownloadsEnabled)
            scheduleInitialCheck()
        }
    }

    private fun scheduleInitialCheck() {
        val id = CoreModuleId.TSUBASA
        val disabled = disabledReason(id)
        if (disabled != null) {
            report(id, "disabled", disabled)
        } else {
            onHintSchedule(id, 0)
            reportPendingCheck(id, "pending_check")
        }
    }

    private fun reportPendingCheck(id: CoreModuleId, reason: String) {
        if (id != CoreModuleId.TSUBASA || lastUpdate?.status == "checking") return
        if (!runCatching { preferences.allowBackgroundDownloadOnCurrentNetwork() }.getOrDefault(false)) {
            report(id, "deferred", "network_policy")
        } else {
            report(id, "queued", reason)
        }
    }

    override fun notifyCatalogRevisionHint(moduleId: CoreModuleId, revision: Long?) {
        if (revision == null || revision <= 0L) return
        if (!remoteCoreUpdatesEnabled || !preferences.backgroundDownloadsEnabled) return
        val adapter = adapters.adapterFor(moduleId)
        if (!adapter.enabledByFeatureFlag) return
        // A signed pointer advances replay protection before the manifest, binary or probe succeeds.
        // Deduplicate only usable revisions. WorkManager coalesces repeated or concurrent hints.
        val state = journals[moduleId]?.snapshot() ?: return
        if (state.hasUsableRevision(revision)) return
        onHintSchedule(moduleId, revision)
        reportPendingCheck(moduleId, "hint")
    }

    override fun retireIdleSlots() {
        retireEpoch.incrementAndGet()
        idleReapJobs.values.forEach { it.cancel() }
        idleReapJobs.clear()
        scope.launch {
            slotPool.retireAllIdleSlots()
        }
    }

    private fun scheduleIdleSlotReap(slotId: CoreProcessSlotId) {
        val timeoutMs = featureConfig.idleSlotTimeoutMs
        if (timeoutMs <= 0L) return
        idleReapJobs.remove(slotId)?.cancel()
        val job = scope.launch {
            delay(timeoutMs)
            slotPool.retireSlotIfIdle(slotId)
        }
        idleReapJobs[slotId] = job
        job.invokeOnCompletion { idleReapJobs.remove(slotId, job) }
    }

    // Periodic work and a configuration hint can overlap in one process.
    private val syncLock = Mutex()

    suspend fun syncEnabledModulesInBackground(
        checkNetworkPolicy: Boolean = true,
        fromHint: Boolean = false,
    ): Map<CoreModuleId, CoreSyncOutcome> = syncLock.withLock {
        val results = linkedMapOf<CoreModuleId, CoreSyncOutcome>()
        for (moduleId in CoreModuleId.entries) {
            val adapter = adapters.adapterFor(moduleId)
            val engine = updateEngines[moduleId] ?: continue
            if (disabledReason(moduleId) == null &&
                (!checkNetworkPolicy || preferences.allowBackgroundDownloadOnCurrentNetwork())
            ) {
                report(moduleId, "checking", if (fromHint) "hint" else "periodic")
            }
            val outcome = engine.syncOnce(
                remoteUpdatesEnabled = remoteCoreUpdatesEnabled,
                moduleFeatureEnabled = adapter.enabledByFeatureFlag,
                checkNetworkPolicy = checkNetworkPolicy,
                onDownloaded = { report(moduleId, "downloaded") },
            )
            reportOutcome(moduleId, outcome)
            results[moduleId] = outcome
            publishStatus(moduleId)
        }
        results
    }

    /** Runs any probe deferred on a low-RAM device once no primary VPN session is active. */
    suspend fun runDeferredProbesIfIdle() {
        if (slotPool.shouldDeferProbe()) return
        for (moduleId in CoreModuleId.entries) {
            val journal = journals[moduleId] ?: continue
            val engine = updateEngines[moduleId] ?: continue
            val staged = journal.snapshot().stagedCandidate ?: continue
            if (staged.stage == CandidateStage.DOWNLOADED) {
                reportOutcome(moduleId, engine.probeStagedCandidateIfAllowed(staged.module))
                publishStatus(moduleId)
            }
        }
    }

    internal fun publishStatus(moduleId: CoreModuleId) {
        statusFlows[moduleId]?.value = computeStatus(moduleId)
    }

    private fun refreshAllStatuses() {
        CoreModuleId.entries.forEach(::publishStatus)
    }

    private fun computeStatus(moduleId: CoreModuleId): CoreModuleStatus {
        val adapter = adapters.adapterFor(moduleId)
        val selector = selectors[moduleId]
        return selector?.computeStatus(
            adapter = adapter,
            backgroundDownloadsEnabled = preferences.backgroundDownloadsEnabled,
            unmeteredOnly = preferences.unmeteredOnly,
        ) ?: CoreModuleStatus(
            moduleId = moduleId,
            enabled = false,
            state = CoreModuleLifecycleState.DISABLED,
            activeVersion = null,
            activeBuild = null,
            activeIsBuiltIn = false,
            stagedVersion = null,
            stagedBuild = null,
            readyForNextConnection = false,
            lastFallbackReason = CoreFallbackReason.NONE,
            backgroundDownloadsEnabled = preferences.backgroundDownloadsEnabled,
            unmeteredOnly = preferences.unmeteredOnly,
        )
    }

    private inner class ManagedCoreSessionHandle(
        override val sessionId: String,
        private val attemptId: String,
        override val moduleId: CoreModuleId,
        private val entry: StoredModuleEntry,
        override val moduleBuild: String,
        override val runtimeBuild: String?,
        override val moduleVersion: String,
        override val abi: String,
        override val isCandidateTrial: Boolean,
        override val usedFallback: Boolean,
        override val fallbackReason: CoreFallbackReason,
        override val proxyEndpoint: LocalProxyEndpoint,
        private val slotConnection: CoreHostSlotConnection,
        private val selector: CoreVersionSelector,
        private val closedFlag: AtomicBoolean,
    ) : CoreSessionHandle {
        override val moduleSha256: String = entry.sha256
        override val moduleSource = if (entry.isBuiltIn) "builtin" else "downloaded"
        override val moduleRevision = if (entry.isBuiltIn) 0L else entry.releaseNumber
        override val update: CoreUpdateObservation?
            get() {
                if (moduleId != CoreModuleId.TSUBASA) return null
                lastUpdate?.let { return it }
                val state = journals[moduleId]?.snapshot()
                val revision = state?.maxAcceptedReleaseNumber
                disabledReason(moduleId)?.let { return CoreUpdateObservation("disabled", it, revision) }
                return when (state?.stagedCandidate?.stage) {
                    CandidateStage.PROBED -> CoreUpdateObservation("probed", "awaiting_connection", revision)
                    CandidateStage.DOWNLOADED -> CoreUpdateObservation("deferred", "probe_deferred", revision)
                    CandidateStage.TRIAL -> CoreUpdateObservation("trial", "awaiting_verification", revision)
                    null -> if (revision != null && revision > 0 && moduleRevision == revision) {
                        CoreUpdateObservation("current", null, revision)
                    } else {
                        CoreUpdateObservation("queued", "pending_check", revision)
                    }
                }
            }
        override val hostApiVersion: Int = CoreHostValidation.HOST_API_V1
        override val isTurboActive: Boolean
            get() = !closedFlag.get() && slotConnection.isTurboActive

        private val pathVerified = AtomicBoolean(false)
        private val promoted = AtomicBoolean(false)
        private var stabilityTimerJob: Job? = null
        private val timerLock = Any()

        override fun reportPathVerified() {
            if (closedFlag.get()) return
            if (!pathVerified.compareAndSet(false, true)) return
            if (!isCandidateTrial) return

            synchronized(timerLock) {
                if (closedFlag.get()) return
                stabilityTimerJob = scope.launch {
                    delay(featureConfig.stabilityPromotionMs)
                    if (!closedFlag.get() && promoted.compareAndSet(false, true)) {
                        if (selector.promoteCandidate(entry.sha256)) {
                            report(moduleId, "activated")
                            publishStatus(moduleId)
                            runCatching {
                                store.garbageCollect(moduleId, journals[moduleId]?.referencedHashes().orEmpty())
                            }
                        }
                    }
                }
            }
        }

        override suspend fun notifyNetworkChanged(): Boolean {
            if (closedFlag.get()) return false
            return slotConnection.notifyNetworkChanged(sessionId)
        }

        override suspend fun notifyWake(): Boolean {
            if (closedFlag.get()) return false
            return slotConnection.notifyWake(sessionId)
        }

        override suspend fun setPowerMode(modeFlags: Int): Boolean {
            if (closedFlag.get()) return false
            return slotConnection.setPowerMode(sessionId, modeFlags)
        }

        override suspend fun stats(): CoreSessionStats? {
            if (closedFlag.get()) return null
            val raw = slotConnection.getStats(sessionId) ?: return null
            return CoreSessionStats(
                rxBytes = raw.rxBytes.coerceAtLeast(0L),
                txBytes = raw.txBytes.coerceAtLeast(0L),
                activeStreams = raw.activeStreams.coerceAtLeast(0),
                uptimeMs = raw.uptimeMs.coerceAtLeast(0L),
                connected = raw.connected,
                moduleBuild = moduleBuild,
                moduleSha256 = moduleSha256,
                fecOverheadPct = raw.fecOverheadPct?.coerceIn(0, 500),
                lossPct = raw.lossPct.takeIf { it.isFinite() }?.roundToInt()?.coerceIn(0, 100),
                rttMs = raw.lastRttMs.coerceIn(0, 30_000),
                turbo = raw.turboDiagnostics(),
            )
        }

        override fun stop(voluntary: Boolean, failureCode: String?) {
            if (!closedFlag.compareAndSet(false, true)) return
            cancelTimer()

            if (voluntary) {
                selector.recordVoluntaryStop(sessionId, entry.sha256, isCandidateTrial)
            } else {
                val (category, reason) = CoreVersionSelector.classifyErrorCode(failureCode)
                selector.recordFailure(
                    sessionId = sessionId,
                    sha256 = entry.sha256,
                    isCandidate = isCandidateTrial,
                    category = category,
                    reason = reason,
                )
            }

            if (isCandidateTrial && !promoted.get()) {
                val staged = journals[moduleId]?.snapshot()?.stagedCandidate
                if (staged?.module?.sha256 == entry.sha256 && staged.stage == CandidateStage.PROBED) {
                    report(moduleId, "probed", "awaiting_connection")
                }
            }

            // Keep the slot marked busy until remote stopSession() completes so a rapid
            // reconnect or server switch cleanly uses the standby slot instead of colliding
            // with an in-flight teardown ("busy").
            val stopEpoch = retireEpoch.get()
            scope.launch {
                runCatching { slotConnection.stopSession(sessionId) }
                val keepWarm = voluntary && slotConnection.isAlive && retireEpoch.get() == stopEpoch
                val shutdownConn = slotPool.releaseSlot(
                    slotId = slotConnection.slotId,
                    sessionId = sessionId,
                    loadedSha256 = entry.sha256,
                    keepWarm = keepWarm,
                )
                if (shutdownConn != null) {
                    runCatching { shutdownConn.shutdownAndAwaitExit() }
                } else if (keepWarm) {
                    if (retireEpoch.get() != stopEpoch) {
                        // retireIdleSlots() raced between the initial check and releaseSlot(); retire now.
                        slotPool.retireSlotIfIdle(slotConnection.slotId)
                    } else {
                        // Never leave a second idle slot resident, and reap this slot after bounded idle time.
                        slotPool.retireIdleSlotsExcept(moduleId, keepSlotId = slotConnection.slotId)
                        scheduleIdleSlotReap(slotConnection.slotId)
                    }
                }
                store.unpinHash(entry.sha256)
                publishStatus(moduleId)
                runDeferredProbesIfIdle()
            }
        }

        fun handleUnexpectedTerminalFailure(errorCode: String) {
            cancelTimer()
            val (category, reason) = CoreVersionSelector.classifyErrorCode(errorCode)
            if (category == SessionFailureCategory.MODULE_DEFECT) {
                report(moduleId, "failed", reason.code)
                selector.markFallbackConsumed(attemptId)
            }
            selector.recordFailure(
                sessionId = sessionId,
                sha256 = entry.sha256,
                isCandidate = isCandidateTrial,
                category = category,
                reason = reason,
            )
            scope.launch {
                runCatching { slotConnection.stopSession(sessionId) }
                val shutdownConn = slotPool.releaseSlot(
                    slotId = slotConnection.slotId,
                    sessionId = sessionId,
                    loadedSha256 = entry.sha256,
                    keepWarm = false,
                )
                runCatching { (shutdownConn ?: slotConnection).shutdownAndAwaitExit() }
                store.unpinHash(entry.sha256)
                publishStatus(moduleId)
                runDeferredProbesIfIdle()
            }
        }

        private fun cancelTimer() {
            synchronized(timerLock) {
                stabilityTimerJob?.cancel()
                stabilityTimerJob = null
            }
        }
    }

    companion object {
        private val CANDIDATE_STARTUP_DEFECT_CODES = setOf(
            "load_failed",
            "self_test_failed",
            "core_dlopen_failed",
            "core_symbol_missing",
            "core_abi_mismatch",
            "core_tamper_detected",
            "core_permission_error",
            "core_process_died",
            "core_process_crashed",
            "core_start_crashed",
            "bind_failed",
            "capability_missing",
            "internal_error",
        )
    }
}
