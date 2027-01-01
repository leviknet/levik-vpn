package com.leviknet.vpn.corehost

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Signed channel pointer (separate from APK latest.json/update.json).
 * Signed by a key holding CoreKeyRole.CHANNEL_POINTER.
 */
@Serializable
data class CoreChannelPointer(
    val formatVersion: Int,
    val packageId: String,
    val distribution: String,
    val moduleId: String,
    val channel: String,
    val releaseNumber: Long,
    val issuedAtEpochSeconds: Long,
    val expiresAtEpochSeconds: Long,
    val manifestSha256: String,
    val manifestRelativePath: String,
    val manifestSignerKeyId: String,
    val rolloutPercentage: Int,
    val deniedHashes: List<String> = emptyList(),
)

/**
 * Per-ABI artifact metadata inside an immutable signed core module manifest.
 */
@Serializable
data class CoreAbiArtifact(
    val abi: String,
    val minApi: Int,
    val size: Long,
    val sha256: String,
    val relativePath: String,
    val libraryFileName: String,
)

/**
 * Immutable signed module manifest (identified by its SHA-256 digest in CoreChannelPointer).
 * Signed by a key holding CoreKeyRole.MANIFEST_RELEASE.
 */
@Serializable
data class CoreModuleManifest(
    val formatVersion: Int,
    val moduleId: String,
    val levikBuild: String,
    val upstreamVersion: String,
    val compatibleApkMinCode: Int,
    val compatibleApkMaxCode: Int,
    val hostApi: Int,
    val configSchemas: List<Int>,
    val serverGenerations: List<String>,
    val requiredCapabilities: List<String>,
    val artifacts: Map<String, CoreAbiArtifact>,
)

data class VerifiedChannelPointer(
    val pointer: CoreChannelPointer,
    val rawPointerSha256: String,
    val normalizedDeniedHashes: Set<String>,
)

data class VerifiedCoreRelease(
    val pointer: CoreChannelPointer,
    val rawPointerSha256: String,
    val manifest: CoreModuleManifest,
    val artifact: CoreAbiArtifact,
    val normalizedDeniedHashes: Set<String>,
)

/**
 * Strict verifier for the independent Direct core-module channel (Plan Section 4.1).
 *
 * Security invariants:
 * - Signature over exact raw bytes is ALWAYS verified before JSON deserialization.
 * - Unknown or malformed JSON fields are rejected (`ignoreUnknownKeys = false`).
 * - Monotonic `releaseNumber` prevents rollback; `acceptedRevisionDigests` prevents
 *   replaying an existing revision with altered bytes.
 * - Role separation: channel pointer requires `CHANNEL_POINTER`, manifest requires `MANIFEST_RELEASE`.
 * - Denylist is propagated from every verified pointer and overrides even built-in modules.
 */
class CoreManifestVerifier(
    private val keyRing: CoreTrustedKeyRing,
    private val expectedPackageId: String,
    private val expectedModuleId: CoreModuleId,
    private val expectedChannel: String,
    private val currentApkVersionCode: Int,
    private val currentApiLevel: Int,
    private val currentAbi: String,
    private val rolloutBucket: Int,
    private val json: Json = STRICT_JSON,
) {
    init {
        require(rolloutBucket in 0..99) { "rolloutBucket must be in 0..99" }
    }

    fun verifyChannelPointer(
        pointerBytes: ByteArray,
        signatureBytes: ByteArray,
        signerKeyId: String,
        nowEpochSeconds: Long,
        maxAcceptedReleaseNumber: Long,
        acceptedRevisionDigests: Map<Long, String>,
    ): VerifiedChannelPointer {
        // 1. Verify exact bytes BEFORE parsing any field!
        keyRing.verifyForRole(
            keyId = signerKeyId,
            requiredRole = CoreKeyRole.CHANNEL_POINTER,
            payload = pointerBytes,
            signatureBytes = signatureBytes,
            maxPayloadBytes = MAX_POINTER_BYTES,
            nowEpochSeconds = nowEpochSeconds,
            label = "Core channel pointer",
        )

        val pointer = try {
            json.decodeFromString(CoreChannelPointer.serializer(), pointerBytes.decodeToString())
        } catch (error: Exception) {
            throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Malformed core channel pointer JSON",
                error,
            )
        }

        if (pointer.formatVersion != SUPPORTED_FORMAT_VERSION) {
            throw CoreVerificationException(
                CoreVerificationFailure.UNSUPPORTED_FORMAT,
                "Unsupported pointer formatVersion: ${pointer.formatVersion}",
            )
        }
        if (pointer.packageId != expectedPackageId) {
            throw CoreVerificationException(
                CoreVerificationFailure.PACKAGE_MISMATCH,
                "Pointer packageId does not match application",
            )
        }
        if (pointer.distribution != DIRECT_DISTRIBUTION) {
            throw CoreVerificationException(
                CoreVerificationFailure.DISTRIBUTION_MISMATCH,
                "Pointer distribution must be direct",
            )
        }
        if (pointer.moduleId != expectedModuleId.wireId) {
            throw CoreVerificationException(
                CoreVerificationFailure.MODULE_MISMATCH,
                "Pointer moduleId mismatch",
            )
        }
        if (pointer.channel != expectedChannel) {
            throw CoreVerificationException(
                CoreVerificationFailure.CHANNEL_MISMATCH,
                "Pointer channel mismatch",
            )
        }
        if (pointer.releaseNumber <= 0L || pointer.issuedAtEpochSeconds <= 0L || pointer.manifestSignerKeyId.isBlank()) {
            throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Pointer releaseNumber, issuedAt, or manifestSignerKeyId is invalid",
            )
        }
        if (pointer.issuedAtEpochSeconds > nowEpochSeconds + MAX_CLOCK_SKEW_SECONDS ||
            pointer.expiresAtEpochSeconds <= nowEpochSeconds ||
            pointer.expiresAtEpochSeconds <= pointer.issuedAtEpochSeconds ||
            pointer.expiresAtEpochSeconds - pointer.issuedAtEpochSeconds > MAX_POINTER_LIFETIME_SECONDS
        ) {
            throw CoreVerificationException(
                CoreVerificationFailure.POINTER_EXPIRED,
                "Channel pointer is expired or has invalid validity bounds",
            )
        }

        val rawDigest = sha256Hex(pointerBytes)
        if (pointer.releaseNumber < maxAcceptedReleaseNumber) {
            throw CoreVerificationException(
                CoreVerificationFailure.ROLLBACK_DETECTED,
                "Pointer releaseNumber rollback (${pointer.releaseNumber} < $maxAcceptedReleaseNumber)",
            )
        }
        val previouslyAcceptedDigest = acceptedRevisionDigests[pointer.releaseNumber]
        if (previouslyAcceptedDigest != null && previouslyAcceptedDigest != rawDigest) {
            throw CoreVerificationException(
                CoreVerificationFailure.REVISION_REPLAY_ALTERED,
                "Revision ${pointer.releaseNumber} replayed with altered bytes",
            )
        }

        val manifestSha = normalizeSha256(pointer.manifestSha256, "manifestSha256")
        validateSafeRelativePath(pointer.manifestRelativePath, expectedSuffix = ".json")
        if (pointer.rolloutPercentage !in 0..100) {
            throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Invalid rolloutPercentage",
            )
        }
        if (pointer.deniedHashes.size > MAX_DENIED_HASHES) {
            throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Too many deniedHashes entries",
            )
        }
        val deniedSet = pointer.deniedHashes.mapTo(linkedSetOf()) { hash ->
            normalizeSha256(hash, "deniedHash")
        }

        return VerifiedChannelPointer(
            pointer = pointer.copy(manifestSha256 = manifestSha),
            rawPointerSha256 = rawDigest,
            normalizedDeniedHashes = deniedSet,
        )
    }

    fun verifyManifestForPointer(
        verifiedPointer: VerifiedChannelPointer,
        manifestBytes: ByteArray,
        manifestSignatureBytes: ByteArray,
        nowEpochSeconds: Long,
        existingDeniedHashes: Set<String> = emptySet(),
    ): VerifiedCoreRelease {
        val pointer = verifiedPointer.pointer
        // Enforce rollout percentage after pointer verification (denied hashes still apply globally).
        if (pointer.rolloutPercentage == 0 || rolloutBucket >= pointer.rolloutPercentage) {
            throw CoreVerificationException(
                CoreVerificationFailure.OUTSIDE_ROLLOUT,
                "Device bucket $rolloutBucket is outside rollout ${pointer.rolloutPercentage}%",
            )
        }

        // 1. Verify exact bytes signature with MANIFEST_RELEASE role BEFORE parsing!
        keyRing.verifyForRole(
            keyId = pointer.manifestSignerKeyId,
            requiredRole = CoreKeyRole.MANIFEST_RELEASE,
            payload = manifestBytes,
            signatureBytes = manifestSignatureBytes,
            maxPayloadBytes = MAX_MANIFEST_BYTES,
            nowEpochSeconds = nowEpochSeconds,
            label = "Core module manifest",
        )

        // 2. Verify manifest SHA-256 matches the immutable hash pinned in the signed pointer!
        val actualManifestSha = sha256Hex(manifestBytes)
        if (actualManifestSha != pointer.manifestSha256) {
            throw CoreVerificationException(
                CoreVerificationFailure.MANIFEST_HASH_MISMATCH,
                "Manifest SHA-256 does not match signed channel pointer",
            )
        }

        val manifest = try {
            json.decodeFromString(CoreModuleManifest.serializer(), manifestBytes.decodeToString())
        } catch (error: Exception) {
            throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Malformed core module manifest JSON",
                error,
            )
        }

        if (manifest.formatVersion != SUPPORTED_FORMAT_VERSION) {
            throw CoreVerificationException(
                CoreVerificationFailure.UNSUPPORTED_FORMAT,
                "Unsupported manifest formatVersion",
            )
        }
        if (manifest.moduleId != expectedModuleId.wireId) {
            throw CoreVerificationException(
                CoreVerificationFailure.MODULE_MISMATCH,
                "Manifest moduleId does not match pointer",
            )
        }
        if (!CoreHostValidation.MODULE_VERSION_REGEX.matches(manifest.levikBuild) ||
            !CoreHostValidation.MODULE_VERSION_REGEX.matches(manifest.upstreamVersion)
        ) {
            throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Invalid manifest build/upstream version string",
            )
        }
        if (manifest.compatibleApkMinCode <= 0 ||
            manifest.compatibleApkMaxCode < manifest.compatibleApkMinCode ||
            currentApkVersionCode !in manifest.compatibleApkMinCode..manifest.compatibleApkMaxCode
        ) {
            throw CoreVerificationException(
                CoreVerificationFailure.INCOMPATIBLE_APK,
                "Module manifest is not compatible with APK versionCode $currentApkVersionCode",
            )
        }
        if (manifest.hostApi != CoreHostValidation.HOST_API_V1) {
            throw CoreVerificationException(
                CoreVerificationFailure.UNSUPPORTED_HOST_API,
                "Unsupported hostApi: ${manifest.hostApi}",
            )
        }
        if (manifest.configSchemas.isEmpty() || manifest.configSchemas.none { it == 1 }) {
            throw CoreVerificationException(
                CoreVerificationFailure.UNSUPPORTED_HOST_API,
                "Manifest does not support config schema v1",
            )
        }
        if (manifest.serverGenerations.isEmpty() ||
            manifest.serverGenerations.size > CoreHostValidation.MAX_GENERATIONS ||
            !manifest.serverGenerations.all { CoreHostValidation.GENERATION_REGEX.matches(it) }
        ) {
            throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Invalid manifest serverGenerations",
            )
        }
        if (manifest.requiredCapabilities.size > CoreHostValidation.MAX_CAPABILITIES ||
            !manifest.requiredCapabilities.all { CoreHostValidation.CAPABILITY_REGEX.matches(it) }
        ) {
            throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Invalid manifest requiredCapabilities",
            )
        }

        if (currentAbi !in CoreHostValidation.SUPPORTED_ABIS) {
            throw CoreVerificationException(
                CoreVerificationFailure.UNSUPPORTED_ABI,
                "Current process ABI $currentAbi is unsupported",
            )
        }
        val artifact = manifest.artifacts[currentAbi]
            ?: throw CoreVerificationException(
                CoreVerificationFailure.UNSUPPORTED_ABI,
                "Manifest contains no artifact for ABI $currentAbi",
            )
        if (artifact.abi != currentAbi) {
            throw CoreVerificationException(
                CoreVerificationFailure.UNSUPPORTED_ABI,
                "Artifact ABI mismatch",
            )
        }
        if (artifact.minApi < MIN_SUPPORTED_API || artifact.minApi > currentApiLevel) {
            throw CoreVerificationException(
                CoreVerificationFailure.UNSUPPORTED_MIN_API,
                "Artifact requires API ${artifact.minApi}, device is API $currentApiLevel",
            )
        }
        if (artifact.size !in MIN_MODULE_BYTES..MAX_MODULE_BYTES) {
            throw CoreVerificationException(
                CoreVerificationFailure.INVALID_ARTIFACT_METADATA,
                "Artifact size ${artifact.size} is outside permitted range",
            )
        }
        val artifactSha = normalizeSha256(artifact.sha256, "artifact.sha256")
        validateSafeRelativePath(artifact.relativePath, expectedSuffix = ".so")
        if (!SAFE_LIBRARY_FILENAME.matches(artifact.libraryFileName) ||
            artifact.libraryFileName != expectedModuleId.defaultLibraryFileName
        ) {
            throw CoreVerificationException(
                CoreVerificationFailure.INVALID_ARTIFACT_METADATA,
                "Artifact libraryFileName does not match APK-chosen module name",
            )
        }

        val combinedDenied = verifiedPointer.normalizedDeniedHashes + existingDeniedHashes
        if (artifactSha in combinedDenied) {
            throw CoreVerificationException(
                CoreVerificationFailure.ARTIFACT_DENIED,
                "Module artifact hash is on the denylist",
            )
        }

        return VerifiedCoreRelease(
            pointer = verifiedPointer.pointer,
            rawPointerSha256 = verifiedPointer.rawPointerSha256,
            manifest = manifest,
            artifact = artifact.copy(sha256 = artifactSha),
            normalizedDeniedHashes = combinedDenied,
        )
    }

    companion object {
        const val SUPPORTED_FORMAT_VERSION = 1
        const val DIRECT_DISTRIBUTION = "direct"
        const val MAX_POINTER_BYTES = 32 * 1024
        const val MAX_MANIFEST_BYTES = 64 * 1024
        const val MIN_MODULE_BYTES = 4 * 1024L
        const val MAX_MODULE_BYTES = 64L * 1024 * 1024
        const val MIN_SUPPORTED_API = 26
        private const val MAX_CLOCK_SKEW_SECONDS = 5L * 60
        private const val MAX_POINTER_LIFETIME_SECONDS = 7L * 24 * 60 * 60
        private const val MAX_DENIED_HASHES = 512
        private val SAFE_PATH_SEGMENT = Regex("^[A-Za-z0-9._+-]+$")
        private val SAFE_LIBRARY_FILENAME = Regex("^lib[a-z0-9_]{1,48}\\.so$")
        private val DOT_SEGMENTS = setOf(".", "..")
        private val STRICT_JSON = Json {
            ignoreUnknownKeys = false
            isLenient = false
            explicitNulls = false
        }

        internal fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }

        internal fun normalizeSha256(value: String, fieldName: String): String {
            val normalized = value.trim().lowercase()
            if (!CoreHostValidation.SHA256_REGEX.matches(normalized)) {
                throw CoreVerificationException(
                    CoreVerificationFailure.MALFORMED_DOCUMENT,
                    "$fieldName is not a valid 64-char hex SHA-256",
                )
            }
            return normalized
        }

        internal fun validateSafeRelativePath(path: String, expectedSuffix: String) {
            if (path.isBlank() ||
                path.length > 256 ||
                path.startsWith('/') ||
                path.contains('\\') ||
                path.contains('%') ||
                path.contains('?') ||
                path.contains('#') ||
                !path.endsWith(expectedSuffix)
            ) {
                throw CoreVerificationException(
                    CoreVerificationFailure.UNTRUSTED_URL,
                    "Unsafe relative artifact path",
                )
            }
            val segments = path.split('/')
            if (segments.isEmpty() || segments.size > 6 ||
                segments.any { seg -> seg in DOT_SEGMENTS || !SAFE_PATH_SEGMENT.matches(seg) }
            ) {
                throw CoreVerificationException(
                    CoreVerificationFailure.UNTRUSTED_URL,
                    "Invalid relative path segments",
                )
            }
        }
    }
}
