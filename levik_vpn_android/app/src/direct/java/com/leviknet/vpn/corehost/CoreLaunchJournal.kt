package com.leviknet.vpn.corehost

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class StoredModuleEntry(
    val moduleId: String,
    val abi: String,
    val sha256: String,
    val size: Long,
    val libraryFileName: String,
    val levikBuild: String,
    val upstreamVersion: String,
    val hostApi: Int,
    val configSchemas: List<Int>,
    val serverGenerations: List<String>,
    val requiredCapabilities: List<String>,
    val compatibleApkMinCode: Int,
    val compatibleApkMaxCode: Int,
    val minApi: Int,
    val releaseNumber: Long,
    val isBuiltIn: Boolean = false,
    val manifestSha256: String? = null,
) {
    fun isCompatibleWith(
        apkVersionCode: Int,
        apiLevel: Int,
        currentAbi: String,
    ): Boolean =
        abi == currentAbi &&
            hostApi == CoreHostValidation.HOST_API_V1 &&
            1 in configSchemas &&
            minApi <= apiLevel &&
            apkVersionCode in compatibleApkMinCode..compatibleApkMaxCode

    fun supportsEndpoint(generation: String, neededCapabilities: Set<String>): Boolean =
        generation in serverGenerations &&
            neededCapabilities.all { it in requiredCapabilities }
}

@Serializable
enum class CandidateStage {
    DOWNLOADED,
    PROBED,
    TRIAL,
}

@Serializable
data class StagedCandidateEntry(
    val module: StoredModuleEntry,
    val stage: CandidateStage,
    val stagedAtEpochMs: Long,
    val probedAtEpochMs: Long? = null,
    val trialStartedAtEpochMs: Long? = null,
    val consecutiveFailures: Int = 0,
)

@Serializable
data class QuarantinedHashEntry(
    val sha256: String,
    val reasonCode: String,
    val quarantinedAtEpochMs: Long,
    val failureCount: Int,
)

@Serializable
enum class LaunchPhase {
    LOAD,
    SELF_TEST,
    START,
}

@Serializable
data class InFlightLaunchRecord(
    val sessionId: String,
    val sha256: String,
    val isCandidate: Boolean,
    val phase: LaunchPhase,
    val startedAtEpochMs: Long,
    val assignmentId: String? = null,
)

@Serializable
data class CoreModuleJournalState(
    val formatVersion: Int = 1,
    val moduleId: String,
    val lastApkVersionCode: Int = 0,
    val maxAcceptedReleaseNumber: Long = 0L,
    val acceptedPointerDigests: Map<Long, String> = emptyMap(),
    val deniedHashes: Set<String> = emptySet(),
    val activeEntry: StoredModuleEntry? = null,
    val previousWorkingEntry: StoredModuleEntry? = null,
    val stagedCandidate: StagedCandidateEntry? = null,
    val quarantinedHashes: Map<String, QuarantinedHashEntry> = emptyMap(),
    val inFlightLaunch: InFlightLaunchRecord? = null,
    val lastFallbackReasonCode: String = CoreFallbackReason.NONE.code,
    val lastCheckedAtEpochMs: Long? = null,
    val pairedAssignments: Map<String, String> = emptyMap(),
)

internal fun CoreModuleJournalState.hasUsableRevision(revision: Long): Boolean {
    val ready = stagedCandidate?.takeIf { it.stage != CandidateStage.DOWNLOADED }?.module
    return listOfNotNull(activeEntry, ready).any {
        it.releaseNumber >= revision && it.sha256 !in deniedHashes && it.sha256 !in quarantinedHashes
    }
}

/**
 * Atomic on-disk launch journal per module (Plan Section 4.1 & 4.2).
 * Survives process crash and device reboot; tracks accepted revisions, denylist,
 * staged candidate probe/promotion state, quarantine, and active/previous working copies.
 */
class CoreLaunchJournal(
    private val journalFile: File,
    private val moduleId: CoreModuleId,
) {
    private val lock = Any()
    private var state: CoreModuleJournalState = loadOrDefault()
    @Volatile
    private var lastCheckedAtVolatile: Long? = state.lastCheckedAtEpochMs

    fun snapshot(): CoreModuleJournalState = synchronized(lock) {
        val checkedAt = lastCheckedAtVolatile
        if (checkedAt != null && checkedAt != state.lastCheckedAtEpochMs) {
            state.copy(lastCheckedAtEpochMs = checkedAt)
        } else {
            state
        }
    }

    fun update(transform: (CoreModuleJournalState) -> CoreModuleJournalState): CoreModuleJournalState =
        synchronized(lock) {
            val next = sanitize(transform(state))
            if (next != state) {
                persistAtomic(next)
                state = next
            }
            state
        }

    /**
     * Recovers from an unexpected process crash or power loss recorded in [inFlightLaunch].
     * If a candidate crashed during LOAD/SELF_TEST/START, quarantines it without touching
     * active or previous working copies.
     */
    fun recoverOnStartup(nowEpochMs: Long): CoreModuleJournalState = update { current ->
        val pending = current.inFlightLaunch
        if (pending == null) {
            // A process exit after start but before the stability timer leaves a valid, unpromoted trial.
            val trial = current.stagedCandidate?.takeIf { it.stage == CandidateStage.TRIAL } ?: return@update current
            return@update current.copy(stagedCandidate = trial.copy(stage = CandidateStage.PROBED))
        }
        if (pending.isCandidate) {
            val reason = when (pending.phase) {
                LaunchPhase.LOAD -> CoreFallbackReason.LOAD_FAILED
                LaunchPhase.SELF_TEST -> CoreFallbackReason.SELF_TEST_FAILED
                LaunchPhase.START -> CoreFallbackReason.CRASHED
            }
            val prevCount = current.quarantinedHashes[pending.sha256]?.failureCount ?: 0
            val quarantined = current.quarantinedHashes + (
                pending.sha256 to QuarantinedHashEntry(
                    sha256 = pending.sha256,
                    reasonCode = reason.code,
                    quarantinedAtEpochMs = nowEpochMs,
                    failureCount = prevCount + 1,
                )
            )
            current.copy(
                inFlightLaunch = null,
                stagedCandidate = current.stagedCandidate?.takeUnless { it.module.sha256 == pending.sha256 },
                quarantinedHashes = quarantined,
                lastFallbackReasonCode = reason.code,
            )
        } else {
            // An active/built-in module crash clears the dirty marker; repeated crashes are handled by runtime.
            current.copy(inFlightLaunch = null)
        }
    }

    /**
     * Re-filters stored active, previous, and staged modules whenever the installed APK
     * versionCode changes (Plan Section 4.2).
     */
    fun refilterForApk(
        apkVersionCode: Int,
        apiLevel: Int,
        abi: String,
    ): CoreModuleJournalState = update { current ->
        if (current.lastApkVersionCode == apkVersionCode) return@update current
        val denied = current.deniedHashes
        fun keepIfCompatible(entry: StoredModuleEntry?): StoredModuleEntry? =
            entry?.takeIf {
                it.sha256 !in denied && it.isCompatibleWith(apkVersionCode, apiLevel, abi)
            }

        val filteredActive = keepIfCompatible(current.activeEntry)
        val filteredPrev = keepIfCompatible(current.previousWorkingEntry)
        val filteredStaged = current.stagedCandidate?.takeIf {
            keepIfCompatible(it.module) != null
        }

        val droppedActive = current.activeEntry != null && filteredActive == null
        val fallbackReason = if (droppedActive) {
            if (current.activeEntry.sha256 in denied) {
                CoreFallbackReason.DENIED_BY_POLICY.code
            } else {
                CoreFallbackReason.INCOMPATIBLE_WITH_APK.code
            }
        } else {
            current.lastFallbackReasonCode
        }

        current.copy(
            lastApkVersionCode = apkVersionCode,
            activeEntry = filteredActive ?: filteredPrev,
            previousWorkingEntry = if (filteredActive != null) filteredPrev else null,
            stagedCandidate = filteredStaged,
            lastFallbackReasonCode = fallbackReason,
        )
    }

    fun recordVerifiedPointer(
        verified: VerifiedChannelPointer,
        checkedAtEpochMs: Long,
    ): CoreModuleJournalState = synchronized(lock) {
        lastCheckedAtVolatile = checkedAtEpochMs
        val current = state
        val pointer = verified.pointer
        val mergedDenied = current.deniedHashes + verified.normalizedDeniedHashes
        val nextMax = maxOf(current.maxAcceptedReleaseNumber, pointer.releaseNumber)
        val nextDigests = (current.acceptedPointerDigests + (pointer.releaseNumber to verified.rawPointerSha256))
            .entries
            .sortedByDescending { it.key }
            .take(MAX_TRACKED_REVISIONS)
            .associate { it.key to it.value }

        val activeDenied = current.activeEntry?.sha256 in mergedDenied
        val prevDenied = current.previousWorkingEntry?.sha256 in mergedDenied
        val stagedDenied = current.stagedCandidate?.module?.sha256 in mergedDenied

        val nextActive = current.activeEntry?.takeUnless { it.sha256 in mergedDenied }
        val nextPrev = current.previousWorkingEntry?.takeUnless { it.sha256 in mergedDenied }
        // A superseded, unpromoted binary must never win the next connect over a signed rollback.
        // Leave the active session and the last working entries intact.
        val nextStaged = current.stagedCandidate?.takeUnless {
            it.module.sha256 in mergedDenied || it.module.releaseNumber < pointer.releaseNumber
        }

        val durableNext = sanitize(
            current.copy(
                maxAcceptedReleaseNumber = nextMax,
                acceptedPointerDigests = nextDigests,
                deniedHashes = mergedDenied,
                activeEntry = nextActive ?: nextPrev,
                previousWorkingEntry = if (nextActive != null) nextPrev else null,
                stagedCandidate = nextStaged,
                lastFallbackReasonCode = if (activeDenied || prevDenied || stagedDenied) {
                    CoreFallbackReason.DENIED_BY_POLICY.code
                } else {
                    current.lastFallbackReasonCode
                },
            ),
        )
        // Skip disk fsync when an unchanged pointer was re-verified and no security state changed.
        if (durableNext != current) {
            val persisted = durableNext.copy(lastCheckedAtEpochMs = checkedAtEpochMs)
            persistAtomic(persisted)
            state = persisted
            persisted
        } else {
            current.copy(lastCheckedAtEpochMs = checkedAtEpochMs)
        }
    }

    fun referencedHashes(): Set<String> = synchronized(lock) {
        buildSet {
            state.activeEntry?.sha256?.let(::add)
            state.previousWorkingEntry?.sha256?.let(::add)
            state.stagedCandidate?.module?.sha256?.let(::add)
        }
    }

    private fun sanitize(value: CoreModuleJournalState): CoreModuleJournalState = value.copy(
        acceptedPointerDigests = value.acceptedPointerDigests.entries
            .sortedByDescending { it.key }
            .take(MAX_TRACKED_REVISIONS)
            .associate { it.key to it.value },
        quarantinedHashes = value.quarantinedHashes.entries
            .sortedByDescending { it.value.quarantinedAtEpochMs }
            .take(MAX_QUARANTINED_HASHES)
            .associate { it.key to it.value },
        pairedAssignments = value.pairedAssignments.entries
            .take(MAX_PAIRED_ASSIGNMENTS)
            .associate { it.key to it.value },
    )

    private fun loadOrDefault(): CoreModuleJournalState {
        if (!journalFile.isFile || journalFile.length() !in 1..MAX_JOURNAL_BYTES) {
            return CoreModuleJournalState(moduleId = moduleId.wireId)
        }
        return runCatching {
            val decoded = JSON.decodeFromString(
                CoreModuleJournalState.serializer(),
                journalFile.readText(Charsets.UTF_8),
            )
            if (decoded.formatVersion == 1 && decoded.moduleId == moduleId.wireId) {
                decoded
            } else {
                CoreModuleJournalState(moduleId = moduleId.wireId)
            }
        }.getOrElse {
            CoreModuleJournalState(moduleId = moduleId.wireId)
        }
    }

    private fun persistAtomic(next: CoreModuleJournalState) {
        val parent = journalFile.parentFile ?: throw IOException("Journal parent directory is null")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("Unable to create core launch journal directory")
        }
        val tmp = File(parent, "${journalFile.name}.tmp")
        val bytes = JSON.encodeToString(next).toByteArray(Charsets.UTF_8)
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        try {
            Files.move(
                tmp.toPath(),
                journalFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Exception) {
            if (!tmp.renameTo(journalFile)) {
                tmp.delete()
                throw IOException("Unable to atomically commit core launch journal")
            }
        }
    }

    companion object {
        private const val MAX_JOURNAL_BYTES = 256L * 1024L
        private const val MAX_TRACKED_REVISIONS = 64
        private const val MAX_QUARANTINED_HASHES = 64
        private const val MAX_PAIRED_ASSIGNMENTS = 64
        private val JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
