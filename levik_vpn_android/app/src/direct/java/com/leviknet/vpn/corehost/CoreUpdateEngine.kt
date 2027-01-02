package com.leviknet.vpn.corehost

import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

sealed interface CoreSyncOutcome {
    data object Disabled : CoreSyncOutcome
    data object SkippedNetworkPolicy : CoreSyncOutcome
    data class UpToDate(val releaseNumber: Long, val outsideRollout: Boolean = false) : CoreSyncOutcome
    data class StagedAndProbed(val entry: StoredModuleEntry) : CoreSyncOutcome
    data class StagedProbeDeferred(val entry: StoredModuleEntry) : CoreSyncOutcome
    data class ProbeRejected(val sha256: String, val errorCode: String) : CoreSyncOutcome
    data class Failed(val reason: String, val cause: Throwable? = null) : CoreSyncOutcome
}

/**
 * Coordinates the signed core-module update pipeline (Plan Section 4.1 & 4.2):
 * key ring refresh -> pointer verify & denylist persist -> manifest verify ->
 * streaming store with 0444/ELF/16KB checks -> memory-class check -> isolated `:core_probe`
 * self-test (zero credentials!) -> stage for next session without interrupting active session A.
 */
class CoreUpdateEngine(
    private val moduleId: CoreModuleId,
    private val channel: String,
    private val verifier: CoreManifestVerifier,
    private val keyRing: CoreTrustedKeyRing,
    private val transport: CoreChannelTransport,
    private val store: CoreStore,
    private val journal: CoreLaunchJournal,
    private val selector: CoreVersionSelector,
    private val slotPool: CoreProcessSlotPool,
    private val preferences: CoreUpdatePreferenceStore,
    private val defaultPointerSignerKeyId: String? = null,
    private val defaultRootSignerKeyId: String? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val probeInFlight = AtomicBoolean(false)

    /**
     * Fetches optional signed release key ring update before checking the channel pointer.
     * Failure to fetch an optional key ring update never destroys existing trusted keys.
     */
    fun refreshKeyRingIfAvailable(): Boolean {
        val rawDoc = runCatching {
            transport.fetchBytes("$channel/keyring.json", CoreDetachedCrypto.MAX_KEYRING_BYTES)
        }.getOrNull() ?: return false
        val rawSig = runCatching {
            transport.fetchBytes("$channel/keyring.json.sig", CoreDetachedCrypto.MAX_SIGNATURE_BYTES)
        }.getOrNull() ?: return false

        val (keyId, sigBytes) = parseDetachedSignatureEnvelope(rawSig, defaultRootSignerKeyId)
            ?: return false
        val nowSec = Instant.ofEpochMilli(nowMs()).epochSecond
        keyRing.applySignedKeyRingUpdate(
            documentBytes = rawDoc,
            signatureBytes = sigBytes,
            signerKeyId = keyId,
            nowEpochSeconds = nowSec,
        )
        return true
    }

    suspend fun syncOnce(
        remoteUpdatesEnabled: Boolean,
        moduleFeatureEnabled: Boolean,
        checkNetworkPolicy: Boolean = true,
        onDownloaded: () -> Unit = {},
    ): CoreSyncOutcome {
        if (!remoteUpdatesEnabled || !moduleFeatureEnabled || !preferences.backgroundDownloadsEnabled) {
            return CoreSyncOutcome.Disabled
        }
        if (checkNetworkPolicy && !preferences.allowBackgroundDownloadOnCurrentNetwork()) {
            return CoreSyncOutcome.SkippedNetworkPolicy
        }

        // Best-effort signed key ring refresh (handles rotation and key revocations).
        runCatching { refreshKeyRingIfAvailable() }

        val nowEpochMs = nowMs()
        val nowEpochSec = nowEpochMs / 1000L
        val currentState = journal.snapshot()

        val pointerPath = "$channel/${moduleId.wireId}/pointer.json"
        val pointerBytes = try {
            transport.fetchBytes(pointerPath, CoreManifestVerifier.MAX_POINTER_BYTES)
        } catch (error: Exception) {
            return CoreSyncOutcome.Failed("pointer_fetch_failed", error)
        }
        val pointerSigRaw = try {
            transport.fetchBytes("$pointerPath.sig", CoreDetachedCrypto.MAX_SIGNATURE_BYTES)
        } catch (error: Exception) {
            return CoreSyncOutcome.Failed("pointer_sig_fetch_failed", error)
        }
        val (pointerKeyId, pointerSigBytes) = parseDetachedSignatureEnvelope(
            pointerSigRaw,
            defaultPointerSignerKeyId,
        ) ?: return CoreSyncOutcome.Failed("pointer_sig_malformed")

        val verifiedPointer = try {
            verifier.verifyChannelPointer(
                pointerBytes = pointerBytes,
                signatureBytes = pointerSigBytes,
                signerKeyId = pointerKeyId,
                nowEpochSeconds = nowEpochSec,
                maxAcceptedReleaseNumber = currentState.maxAcceptedReleaseNumber,
                acceptedRevisionDigests = currentState.acceptedPointerDigests,
            )
        } catch (error: CoreVerificationException) {
            return CoreSyncOutcome.Failed(error.reason.name.lowercase(), error)
        }

        // Always persist verified monotonic revision & denylist immediately (even if outside rollout).
        val afterPointerState = journal.recordVerifiedPointer(verifiedPointer, checkedAtEpochMs = nowEpochMs)

        // Skip downloading manifest & binary when outside rollout cohort to avoid wasted background traffic.
        val rolloutPct = verifiedPointer.pointer.rolloutPercentage
        if (rolloutPct == 0 || preferences.rolloutBucket >= rolloutPct) {
            return CoreSyncOutcome.UpToDate(verifiedPointer.pointer.releaseNumber, outsideRollout = true)
        }

        // Pointer is already verified and denylist applied. If the exact (releaseNumber, manifestSha256)
        // is already active or staged+probed, skip re-downloading manifest.json + .sig.
        val pointerRelease = verifiedPointer.pointer.releaseNumber
        val pointerManifestSha = verifiedPointer.pointer.manifestSha256
        if (afterPointerState.activeEntry != null &&
            afterPointerState.activeEntry.releaseNumber == pointerRelease &&
            afterPointerState.activeEntry.manifestSha256 == pointerManifestSha
        ) {
            runCatching { store.garbageCollect(moduleId, journal.referencedHashes()) }
            return CoreSyncOutcome.UpToDate(pointerRelease)
        }
        val stagedForPointer = afterPointerState.stagedCandidate
        if (stagedForPointer != null &&
            stagedForPointer.module.releaseNumber == pointerRelease &&
            stagedForPointer.module.manifestSha256 == pointerManifestSha
        ) {
            return if (stagedForPointer.stage == CandidateStage.PROBED ||
                stagedForPointer.stage == CandidateStage.TRIAL
            ) {
                CoreSyncOutcome.StagedAndProbed(stagedForPointer.module)
            } else {
                probeStagedCandidateIfAllowed(stagedForPointer.module)
            }
        }

        val manifestPath = verifiedPointer.pointer.manifestRelativePath
        val manifestBytes = try {
            transport.fetchBytes(manifestPath, CoreManifestVerifier.MAX_MANIFEST_BYTES)
        } catch (error: Exception) {
            return CoreSyncOutcome.Failed("manifest_fetch_failed", error)
        }
        val manifestSigRaw = try {
            transport.fetchBytes("$manifestPath.sig", CoreDetachedCrypto.MAX_SIGNATURE_BYTES)
        } catch (error: Exception) {
            return CoreSyncOutcome.Failed("manifest_sig_fetch_failed", error)
        }
        val (_, manifestSigBytes) = parseDetachedSignatureEnvelope(
            manifestSigRaw,
            verifiedPointer.pointer.manifestSignerKeyId,
        ) ?: return CoreSyncOutcome.Failed("manifest_sig_malformed")

        val verifiedRelease = try {
            verifier.verifyManifestForPointer(
                verifiedPointer = verifiedPointer,
                manifestBytes = manifestBytes,
                manifestSignatureBytes = manifestSigBytes,
                nowEpochSeconds = nowEpochSec,
                existingDeniedHashes = afterPointerState.deniedHashes,
            )
        } catch (error: CoreVerificationException) {
            return if (error.reason == CoreVerificationFailure.OUTSIDE_ROLLOUT) {
                CoreSyncOutcome.UpToDate(verifiedPointer.pointer.releaseNumber, outsideRollout = true)
            } else {
                CoreSyncOutcome.Failed(error.reason.name.lowercase(), error)
            }
        }

        val targetSha = verifiedRelease.artifact.sha256
        if (targetSha in afterPointerState.quarantinedHashes) {
            return CoreSyncOutcome.Failed("candidate_quarantined")
        }
        if (afterPointerState.activeEntry?.sha256 == targetSha) {
            runCatching { store.garbageCollect(moduleId, journal.referencedHashes()) }
            return CoreSyncOutcome.UpToDate(verifiedRelease.pointer.releaseNumber)
        }
        val existingStaged = afterPointerState.stagedCandidate
        if (existingStaged != null && existingStaged.module.sha256 == targetSha) {
            return if (existingStaged.stage == CandidateStage.PROBED || existingStaged.stage == CandidateStage.TRIAL) {
                CoreSyncOutcome.StagedAndProbed(existingStaged.module)
            } else {
                probeStagedCandidateIfAllowed(existingStaged.module)
            }
        }

        if (!preferences.backgroundDownloadsEnabled) return CoreSyncOutcome.Disabled
        if (checkNetworkPolicy && !preferences.allowBackgroundDownloadOnCurrentNetwork()) {
            return CoreSyncOutcome.SkippedNetworkPolicy
        }
        val storedFile = try {
            transport.streamBinary(
                relativePath = verifiedRelease.artifact.relativePath,
                expectedSize = verifiedRelease.artifact.size,
            ) { input ->
                store.storeVerifiedModule(moduleId, verifiedRelease.artifact, input)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            return CoreSyncOutcome.Failed(
                if (error is CoreStoreException) "binary_store_failed" else "binary_fetch_failed",
                error,
            )
        }

        val entry = StoredModuleEntry(
            moduleId = moduleId.wireId,
            abi = verifiedRelease.artifact.abi,
            sha256 = targetSha,
            size = verifiedRelease.artifact.size,
            libraryFileName = storedFile.name,
            levikBuild = verifiedRelease.manifest.levikBuild,
            upstreamVersion = verifiedRelease.manifest.upstreamVersion,
            hostApi = verifiedRelease.manifest.hostApi,
            configSchemas = verifiedRelease.manifest.configSchemas,
            serverGenerations = verifiedRelease.manifest.serverGenerations,
            requiredCapabilities = verifiedRelease.manifest.requiredCapabilities,
            compatibleApkMinCode = verifiedRelease.manifest.compatibleApkMinCode,
            compatibleApkMaxCode = verifiedRelease.manifest.compatibleApkMaxCode,
            minApi = verifiedRelease.artifact.minApi,
            releaseNumber = verifiedRelease.pointer.releaseNumber,
            isBuiltIn = false,
            manifestSha256 = verifiedRelease.pointer.manifestSha256,
        )

        selector.markCandidateDownloaded(entry)
        onDownloaded()
        val probeOutcome = probeStagedCandidateIfAllowed(entry)
        runCatching { store.garbageCollect(moduleId, journal.referencedHashes()) }
        return probeOutcome
    }

    /**
     * Runs an isolated `:core_probe` verification (describe + selfTest with ZERO credentials)
     * unless deferred on a low-RAM device with an active primary VPN session.
     */
    suspend fun probeStagedCandidateIfAllowed(entry: StoredModuleEntry): CoreSyncOutcome {
        if (slotPool.shouldDeferProbe()) {
            return CoreSyncOutcome.StagedProbeDeferred(entry)
        }
        return probeCandidateNow(entry)
    }

    suspend fun probeCandidateNow(entry: StoredModuleEntry): CoreSyncOutcome {
        if (!probeInFlight.compareAndSet(false, true)) {
            return CoreSyncOutcome.StagedProbeDeferred(entry)
        }
        val probeSessionId = "probe-${entry.sha256.take(12)}-${nowMs()}"
        var connection: CoreHostSlotConnection? = null
        var pinned = false
        try {
            val verifiedFile = try {
                store.verifyBeforeLoad(entry)
            } catch (error: CoreStoreException) {
                selector.recordFailure(
                    sessionId = probeSessionId,
                    sha256 = entry.sha256,
                    isCandidate = true,
                    category = SessionFailureCategory.MODULE_DEFECT,
                    reason = CoreFallbackReason.LOAD_FAILED,
                )
                return CoreSyncOutcome.ProbeRejected(entry.sha256, "core_tamper_detected")
            }

            store.pinHash(entry.sha256)
            pinned = true
            selector.recordLaunchBegin(
                sessionId = probeSessionId,
                entry = entry,
                isCandidate = true,
                phase = LaunchPhase.SELF_TEST,
            )
            connection = slotPool.acquireSlotForSession(
                moduleId = moduleId,
                mode = CoreSessionMode.PROBE,
                targetSha256 = entry.sha256,
                sessionId = probeSessionId,
            )
            val outcome = connection.describeAndSelfTest(
                moduleId = moduleId,
                libraryPath = verifiedFile.absolutePath,
                expectedSha256 = entry.sha256,
                hostApiVersion = CoreHostValidation.HOST_API_V1,
            )
            val desc = outcome.describe
            if (desc.hostApi != CoreHostValidation.HOST_API_V1 ||
                desc.moduleId != moduleId.wireId ||
                desc.levikBuild != entry.levikBuild ||
                desc.abi.isNotEmpty() && desc.abi != entry.abi ||
                !desc.supportedConfigSchemas.containsAll(entry.configSchemas) ||
                !desc.supportedGenerations.containsAll(entry.serverGenerations) ||
                !desc.capabilities.containsAll(entry.requiredCapabilities) ||
                outcome.selfTest.moduleId != desc.moduleId ||
                outcome.selfTest.levikBuild != desc.levikBuild ||
                !outcome.selfTest.ok
            ) {
                throw CoreHostException("self_test_failed", "Probe metadata mismatch")
            }

            selector.clearInFlightLaunch(probeSessionId)
            selector.markCandidateProbed(entry.sha256)
            return CoreSyncOutcome.StagedAndProbed(entry)
        } catch (error: CancellationException) {
            selector.clearInFlightLaunch(probeSessionId)
            throw error
        } catch (error: Throwable) {
            val code = (error as? CoreHostException)?.code ?: "self_test_failed"
            if (code == "busy") {
                selector.clearInFlightLaunch(probeSessionId)
                return CoreSyncOutcome.StagedProbeDeferred(entry)
            }
            val (_, reason) = CoreVersionSelector.classifyErrorCode(code)
            val effectiveReason = if (reason == CoreFallbackReason.NONE) {
                CoreFallbackReason.SELF_TEST_FAILED
            } else {
                reason
            }
            selector.recordFailure(
                sessionId = probeSessionId,
                sha256 = entry.sha256,
                isCandidate = true,
                category = SessionFailureCategory.MODULE_DEFECT,
                reason = effectiveReason,
            )
            return CoreSyncOutcome.ProbeRejected(entry.sha256, code)
        } finally {
            withContext(NonCancellable) {
                connection?.let { conn ->
                    val toShutdown = slotPool.releaseSlot(
                        slotId = conn.slotId,
                        sessionId = probeSessionId,
                        loadedSha256 = entry.sha256,
                        keepWarm = false,
                    )
                    // Always exit `:core_probe` process after probe so it consumes zero background RAM.
                    runCatching { (toShutdown ?: conn).shutdownAndAwaitExit() }
                }
            }
            if (pinned) store.unpinHash(entry.sha256)
            probeInFlight.set(false)
        }
    }

    companion object {
        private val KEY_ID_PREFIX = Regex("^([a-z0-9][a-z0-9._-]{0,63}):([A-Za-z0-9+/=_-]+)$")

        /**
         * Parses detached `.sig` bytes in either `<keyId>:<base64>` envelope format or raw `<base64>`
         * with an explicit [fallbackKeyId].
         */
        internal fun parseDetachedSignatureEnvelope(
            rawSignatureBytes: ByteArray,
            fallbackKeyId: String?,
        ): Pair<String, ByteArray>? {
            val trimmed = rawSignatureBytes.decodeToString().trim()
            if (trimmed.isEmpty()) return null
            val match = KEY_ID_PREFIX.matchEntire(trimmed)
            if (match != null) {
                val keyId = match.groupValues[1]
                val b64 = match.groupValues[2]
                return keyId to b64.toByteArray(Charsets.UTF_8)
            }
            val keyId = fallbackKeyId?.takeIf { it.isNotBlank() } ?: return null
            return keyId to trimmed.toByteArray(Charsets.UTF_8)
        }
    }
}
