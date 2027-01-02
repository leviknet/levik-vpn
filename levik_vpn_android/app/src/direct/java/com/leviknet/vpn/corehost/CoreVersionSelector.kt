package com.leviknet.vpn.corehost

import java.util.concurrent.ConcurrentHashMap

data class SelectedModulePlan(
    val entry: StoredModuleEntry,
    val isCandidateTrial: Boolean,
    val usedFallback: Boolean,
    val fallbackReason: CoreFallbackReason,
)

enum class SessionFailureCategory {
    /** Genuine release defect (load error, ABI error, self-test failure, init crash, process crash). */
    MODULE_DEFECT,

    /** External/environmental condition (no network, UDP blocked, subscription revoked, OS LMK kill). */
    EXTERNAL_NON_DEFECT,
}

/**
 * Pure deterministic module selector & lifecycle state machine (Plan Section 4.1 & 4.2).
 *
 * Enforces:
 * - Denylist overrides ALL versions, including the APK built-in module.
 * - Immutable module selection for the lifetime of a session.
 * - Staged candidate B is selected ONLY after passing isolated probe (`CandidateStage.PROBED`).
 * - At most ONE automatic fallback per connect `attemptId`.
 * - Promotion of candidate B requires real path verification + 60s stability without crash;
 *   voluntary short disconnects never penalize the candidate.
 * - Non-defect failures (network/UDP/subscription/OS eviction) never quarantine a release.
 */
class CoreVersionSelector(
    private val moduleId: CoreModuleId,
    private val journal: CoreLaunchJournal,
    private val builtInProvider: () -> StoredModuleEntry?,
    private val apkVersionCode: Int,
    private val apiLevel: Int,
    private val abi: String,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val fallbackUsedByAttempt = ConcurrentHashMap<String, Boolean>()

    fun allEligibleModules(): List<StoredModuleEntry> {
        val state = journal.snapshot()
        val denied = state.deniedHashes
        val quarantined = state.quarantinedHashes.keys
        val builtIn = builtInProvider()

        return listOfNotNull(
            state.stagedCandidate?.takeIf { it.stage != CandidateStage.DOWNLOADED }?.module,
            state.activeEntry,
            state.previousWorkingEntry,
            builtIn,
        )
            .distinctBy { it.sha256 }
            .filter { entry ->
                entry.sha256 !in denied &&
                    entry.sha256 !in quarantined &&
                    entry.isCompatibleWith(apkVersionCode, apiLevel, abi)
            }
    }

    fun selectForSession(
        attemptId: String,
        serverGeneration: String,
        requiredCapabilities: Set<String>,
        excludeHashes: Set<String> = emptySet(),
        isFallbackRetry: Boolean = false,
        priorFailureReason: CoreFallbackReason = CoreFallbackReason.NONE,
    ): SelectedModulePlan? {
        if (isFallbackRetry) {
            val previous = fallbackUsedByAttempt.putIfAbsent(attemptId, true)
            if (previous == true) {
                // Plan Section 4.2: at most ONE automatic fallback per connect attempt.
                return null
            }
        }

        val state = journal.snapshot()
        val denied = state.deniedHashes
        val quarantined = state.quarantinedHashes.keys
        val builtIn = builtInProvider()

        fun eligible(entry: StoredModuleEntry?): StoredModuleEntry? = entry?.takeIf {
            it.sha256 !in denied &&
                it.sha256 !in quarantined &&
                it.sha256 !in excludeHashes &&
                it.isCompatibleWith(apkVersionCode, apiLevel, abi) &&
                it.supportsEndpoint(serverGeneration, requiredCapabilities)
        }

        val probedCandidate = state.stagedCandidate
            ?.takeIf { it.stage == CandidateStage.PROBED || it.stage == CandidateStage.TRIAL }
            ?.module
            ?.let(::eligible)
        if (probedCandidate != null && !isFallbackRetry) {
            return SelectedModulePlan(
                entry = probedCandidate,
                isCandidateTrial = true,
                usedFallback = false,
                fallbackReason = CoreFallbackReason.NONE,
            )
        }

        val active = eligible(state.activeEntry)
        if (active != null) {
            return SelectedModulePlan(
                entry = active,
                isCandidateTrial = false,
                usedFallback = isFallbackRetry,
                fallbackReason = if (isFallbackRetry) priorFailureReason else CoreFallbackReason.NONE,
            )
        }

        val previous = eligible(state.previousWorkingEntry)
        if (previous != null) {
            return SelectedModulePlan(
                entry = previous,
                isCandidateTrial = false,
                usedFallback = true,
                fallbackReason = if (priorFailureReason != CoreFallbackReason.NONE) {
                    priorFailureReason
                } else {
                    CoreFallbackReason.fromCode(state.lastFallbackReasonCode)
                },
            )
        }

        val fallbackBuiltIn = eligible(builtIn)
        if (fallbackBuiltIn != null) {
            return SelectedModulePlan(
                entry = fallbackBuiltIn,
                isCandidateTrial = false,
                usedFallback = isFallbackRetry || state.activeEntry != null,
                fallbackReason = if (priorFailureReason != CoreFallbackReason.NONE) {
                    priorFailureReason
                } else if (state.activeEntry != null) {
                    CoreFallbackReason.fromCode(state.lastFallbackReasonCode)
                } else {
                    CoreFallbackReason.NONE
                },
            )
        }

        return null
    }

    fun canFallbackForAttempt(attemptId: String): Boolean =
        fallbackUsedByAttempt[attemptId] != true

    fun markFallbackConsumed(attemptId: String) {
        fallbackUsedByAttempt[attemptId] = true
    }

    fun clearAttemptBudget(attemptId: String) {
        fallbackUsedByAttempt.remove(attemptId)
        if (fallbackUsedByAttempt.size > MAX_TRACKED_ATTEMPTS) {
            fallbackUsedByAttempt.clear()
        }
    }

    fun markCandidateDownloaded(entry: StoredModuleEntry) {
        journal.update { current ->
            if (entry.sha256 in current.deniedHashes || entry.sha256 in current.quarantinedHashes) {
                return@update current
            }
            if (current.activeEntry?.sha256 == entry.sha256) {
                // Already active; nothing to stage.
                return@update current
            }
            current.copy(
                stagedCandidate = StagedCandidateEntry(
                    module = entry,
                    stage = CandidateStage.DOWNLOADED,
                    stagedAtEpochMs = nowMs(),
                ),
            )
        }
    }

    fun markCandidateProbed(sha256: String) {
        journal.update { current ->
            val candidate = current.stagedCandidate ?: return@update current
            if (candidate.module.sha256 != sha256) return@update current
            current.copy(
                stagedCandidate = candidate.copy(
                    stage = CandidateStage.PROBED,
                    probedAtEpochMs = nowMs(),
                ),
            )
        }
    }

    fun isDeniedOut(
        serverGeneration: String,
        requiredCapabilities: Set<String>,
    ): Boolean {
        val state = journal.snapshot()
        val denied = state.deniedHashes
        if (denied.isEmpty()) return false
        val compatible = listOfNotNull(
            state.stagedCandidate?.takeIf { it.stage == CandidateStage.PROBED || it.stage == CandidateStage.TRIAL }?.module,
            state.activeEntry,
            state.previousWorkingEntry,
            builtInProvider(),
        )
            .distinctBy { it.sha256 }
            .filter {
                it.isCompatibleWith(apkVersionCode, apiLevel, abi) &&
                    it.supportsEndpoint(serverGeneration, requiredCapabilities)
            }
        return compatible.isNotEmpty() && compatible.all { it.sha256 in denied }
    }

    fun recordLaunchBegin(
        sessionId: String,
        entry: StoredModuleEntry,
        isCandidate: Boolean,
        phase: LaunchPhase,
        assignmentId: String? = null,
    ) {
        journal.update { current ->
            // Only transition a PROBED candidate into TRIAL when starting a real VPN session;
            // never promote a DOWNLOADED candidate during :core_probe SELF_TEST or LOAD.
            val nextStaged = if (isCandidate &&
                phase == LaunchPhase.START &&
                current.stagedCandidate?.module?.sha256 == entry.sha256 &&
                current.stagedCandidate.stage == CandidateStage.PROBED
            ) {
                current.stagedCandidate.copy(
                    stage = CandidateStage.TRIAL,
                    trialStartedAtEpochMs = nowMs(),
                )
            } else {
                current.stagedCandidate
            }
            val nextPairs = if (assignmentId != null) {
                current.pairedAssignments + (assignmentId to entry.sha256)
            } else {
                current.pairedAssignments
            }
            current.copy(
                stagedCandidate = nextStaged,
                inFlightLaunch = InFlightLaunchRecord(
                    sessionId = sessionId,
                    sha256 = entry.sha256,
                    isCandidate = isCandidate,
                    phase = phase,
                    startedAtEpochMs = nowMs(),
                    assignmentId = assignmentId,
                ),
                pairedAssignments = nextPairs,
            )
        }
    }

    fun clearInFlightLaunch(sessionId: String) {
        journal.update { current ->
            if (current.inFlightLaunch?.sessionId == sessionId) {
                current.copy(inFlightLaunch = null)
            } else {
                current
            }
        }
    }

    /**
     * Promotes a verified candidate after real path check + 60s continuous stability.
     * Moves previous active version into `previousWorkingEntry` for rollback safety.
     */
    fun promoteCandidate(sha256: String): Boolean {
        var promoted = false
        journal.update { current ->
            val candidate = current.stagedCandidate ?: return@update current
            if (candidate.module.sha256 != sha256 || sha256 in current.deniedHashes) {
                return@update current
            }
            promoted = true
            val priorActive = current.activeEntry?.takeUnless {
                it.sha256 == sha256 || it.sha256 in current.deniedHashes
            }
            current.copy(
                activeEntry = candidate.module,
                previousWorkingEntry = priorActive ?: current.previousWorkingEntry?.takeUnless {
                    it.sha256 == sha256 || it.sha256 in current.deniedHashes
                },
                stagedCandidate = null,
                inFlightLaunch = current.inFlightLaunch?.takeUnless { it.sha256 == sha256 },
                lastFallbackReasonCode = CoreFallbackReason.NONE.code,
            )
        }
        return promoted
    }

    /**
     * Handles voluntary short disconnect without penalizing a candidate trial:
     * returns TRIAL back to PROBED so the next connection can still verify and promote it.
     */
    fun recordVoluntaryStop(sessionId: String, sha256: String, isCandidate: Boolean) {
        journal.update { current ->
            val nextStaged = if (isCandidate &&
                current.stagedCandidate?.module?.sha256 == sha256 &&
                current.stagedCandidate.stage == CandidateStage.TRIAL
            ) {
                current.stagedCandidate.copy(stage = CandidateStage.PROBED)
            } else {
                current.stagedCandidate
            }
            current.copy(
                stagedCandidate = nextStaged,
                inFlightLaunch = current.inFlightLaunch?.takeUnless { it.sessionId == sessionId },
            )
        }
    }

    /**
     * Records a session or probe failure. Only genuine [SessionFailureCategory.MODULE_DEFECT]
     * failures quarantine the offending hash; environmental failures never quarantine a release.
     */
    fun recordFailure(
        sessionId: String,
        sha256: String,
        isCandidate: Boolean,
        category: SessionFailureCategory,
        reason: CoreFallbackReason,
    ) {
        journal.update { current ->
            val clearedInFlight = current.inFlightLaunch?.takeUnless { it.sessionId == sessionId }
            if (category == SessionFailureCategory.EXTERNAL_NON_DEFECT) {
                val restoredStaged = if (isCandidate && current.stagedCandidate?.module?.sha256 == sha256) {
                    current.stagedCandidate.copy(stage = CandidateStage.PROBED)
                } else {
                    current.stagedCandidate
                }
                return@update current.copy(
                    stagedCandidate = restoredStaged,
                    inFlightLaunch = clearedInFlight,
                )
            }

            val prevCount = current.quarantinedHashes[sha256]?.failureCount ?: 0
            val nextQuarantined = current.quarantinedHashes + (
                sha256 to QuarantinedHashEntry(
                    sha256 = sha256,
                    reasonCode = reason.code,
                    quarantinedAtEpochMs = nowMs(),
                    failureCount = prevCount + 1,
                )
            )
            val nextStaged = current.stagedCandidate?.takeUnless { it.module.sha256 == sha256 }
            val nextActive = current.activeEntry?.takeUnless { it.sha256 == sha256 }
            val nextPrev = current.previousWorkingEntry?.takeUnless { it.sha256 == sha256 }
            current.copy(
                activeEntry = nextActive ?: nextPrev,
                previousWorkingEntry = if (nextActive != null) nextPrev else null,
                stagedCandidate = nextStaged,
                quarantinedHashes = nextQuarantined,
                inFlightLaunch = clearedInFlight,
                lastFallbackReasonCode = reason.code,
            )
        }
    }

    fun computeCapabilities(adapter: CoreModuleAdapterDescriptor): CoreModuleCapabilities {
        if (!adapter.enabledByFeatureFlag) {
            return CoreModuleCapabilities(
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
        }
        val state = journal.snapshot()
        val denied = state.deniedHashes
        val quarantined = state.quarantinedHashes.keys
        val builtIn = builtInProvider()

        fun usable(entry: StoredModuleEntry?): StoredModuleEntry? = entry?.takeIf {
            it.sha256 !in denied &&
                it.sha256 !in quarantined &&
                it.isCompatibleWith(apkVersionCode, apiLevel, abi)
        }

        val active = usable(state.activeEntry) ?: usable(builtIn)
        val fallback = usable(state.previousWorkingEntry) ?: usable(builtIn)?.takeUnless { it.sha256 == active?.sha256 }
        val staged = state.stagedCandidate
            ?.takeIf { it.stage == CandidateStage.PROBED || it.stage == CandidateStage.TRIAL }
            ?.module
            ?.let(::usable)

        val workingGens = active?.serverGenerations?.toSet().orEmpty()
        val fallbackGens = fallback?.serverGenerations?.toSet().orEmpty()
        val stagedGens = staged?.serverGenerations?.toSet().orEmpty()
        val advertised = (workingGens + stagedGens + fallbackGens).distinct()
        val runnable = adapter.enabledByFeatureFlag && (active != null || fallback != null || staged != null)

        return CoreModuleCapabilities(
            moduleId = moduleId,
            enabled = adapter.enabledByFeatureFlag,
            hostApiVersion = adapter.hostApiVersion,
            supportedConfigSchemas = adapter.supportedConfigSchemas,
            workingGenerations = workingGens,
            fallbackGenerations = fallbackGens,
            advertisedGenerations = advertised,
            capabilities = (active ?: staged ?: fallback)?.requiredCapabilities?.toSet().orEmpty(),
            hasRunnableModule = runnable,
            activeModuleSha256 = active?.sha256,
            stagedCandidateSha256 = staged?.sha256,
            stagedCandidateGenerations = stagedGens,
        )
    }

    fun computeStatus(
        adapter: CoreModuleAdapterDescriptor,
        backgroundDownloadsEnabled: Boolean,
        unmeteredOnly: Boolean,
    ): CoreModuleStatus {
        val state = journal.snapshot()
        if (!adapter.enabledByFeatureFlag) {
            return CoreModuleStatus(
                moduleId = moduleId,
                enabled = false,
                state = CoreModuleLifecycleState.DISABLED,
                activeVersion = null,
                activeBuild = null,
                activeIsBuiltIn = false,
                stagedVersion = null,
                stagedBuild = null,
                readyForNextConnection = false,
                lastFallbackReason = CoreFallbackReason.fromCode(state.lastFallbackReasonCode),
                backgroundDownloadsEnabled = backgroundDownloadsEnabled,
                unmeteredOnly = unmeteredOnly,
                lastCheckedAtEpochMs = state.lastCheckedAtEpochMs,
            )
        }
        val denied = state.deniedHashes
        val quarantined = state.quarantinedHashes.keys
        val builtIn = builtInProvider()

        fun usable(entry: StoredModuleEntry?): StoredModuleEntry? = entry?.takeIf {
            it.sha256 !in denied &&
                it.sha256 !in quarantined &&
                it.isCompatibleWith(apkVersionCode, apiLevel, abi)
        }

        val dynamicActive = usable(state.activeEntry)
        val dynamicFallback = usable(state.previousWorkingEntry)
        val usableBuiltIn = usable(builtIn)
        val effectiveActive = dynamicActive ?: dynamicFallback ?: usableBuiltIn
        val stagedProbed = state.stagedCandidate
            ?.takeIf { it.stage == CandidateStage.PROBED || it.stage == CandidateStage.TRIAL }
            ?.module
            ?.let(::usable)
        val fallbackReason = CoreFallbackReason.fromCode(state.lastFallbackReasonCode)

        val lifecycleState = when {
            !adapter.enabledByFeatureFlag -> CoreModuleLifecycleState.DISABLED
            effectiveActive == null && stagedProbed == null -> CoreModuleLifecycleState.UNAVAILABLE_DENIED
            stagedProbed != null -> CoreModuleLifecycleState.READY_FOR_NEXT_CONNECT
            fallbackReason != CoreFallbackReason.NONE && dynamicActive == null -> CoreModuleLifecycleState.FALLBACK_ACTIVE
            effectiveActive?.isBuiltIn == true -> CoreModuleLifecycleState.BUILT_IN_ACTIVE
            else -> CoreModuleLifecycleState.DYNAMIC_ACTIVE
        }

        return CoreModuleStatus(
            moduleId = moduleId,
            enabled = adapter.enabledByFeatureFlag,
            state = lifecycleState,
            activeVersion = effectiveActive?.upstreamVersion,
            activeBuild = effectiveActive?.levikBuild,
            activeIsBuiltIn = effectiveActive?.isBuiltIn ?: false,
            stagedVersion = stagedProbed?.upstreamVersion,
            stagedBuild = stagedProbed?.levikBuild,
            readyForNextConnection = stagedProbed != null,
            lastFallbackReason = fallbackReason,
            backgroundDownloadsEnabled = backgroundDownloadsEnabled,
            unmeteredOnly = unmeteredOnly,
            lastCheckedAtEpochMs = state.lastCheckedAtEpochMs,
        )
    }

    companion object {
        private const val MAX_TRACKED_ATTEMPTS = 128

        fun classifyErrorCode(errorCode: String?): Pair<SessionFailureCategory, CoreFallbackReason> =
            when (errorCode) {
                "load_failed",
                "core_dlopen_failed",
                "core_symbol_missing",
                "core_abi_mismatch",
                "core_tamper_detected",
                "core_permission_error",
                -> SessionFailureCategory.MODULE_DEFECT to CoreFallbackReason.LOAD_FAILED

                "self_test_failed",
                "core_self_test_failed",
                -> SessionFailureCategory.MODULE_DEFECT to CoreFallbackReason.SELF_TEST_FAILED

                "core_process_died",
                "core_process_crashed",
                "core_start_crashed",
                "capability_missing",
                "internal_error",
                -> SessionFailureCategory.MODULE_DEFECT to CoreFallbackReason.CRASHED

                else -> SessionFailureCategory.EXTERNAL_NON_DEFECT to CoreFallbackReason.NONE
            }
    }
}
