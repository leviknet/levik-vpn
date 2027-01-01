package com.leviknet.vpn.corehost

import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class CoreKeyAlgorithm(val wireName: String) {
    ECDSA_P256("ecdsa-p256"),
    ED25519("ed25519"),
    ;

    companion object {
        fun fromWireName(value: String): CoreKeyAlgorithm? =
            entries.firstOrNull { it.wireName == value }
    }
}

@Serializable
enum class CoreKeyRole {
    /** Signs channel pointer freshness & rollout metadata; CANNOT alone sign executables or revoke keys. */
    @SerialName("channel_pointer")
    CHANNEL_POINTER,

    /** Signs immutable module release manifests (executable hashes & compatibility bounds). */
    @SerialName("manifest_release")
    MANIFEST_RELEASE,

    /** Signs release key ring updates & revocations (root / backup root only). */
    @SerialName("key_rotation")
    KEY_ROTATION,
}

@Serializable
data class CorePublicKeyEntry(
    val keyId: String,
    val algorithm: String = "ecdsa-p256",
    val publicKeyBase64: String,
    val roles: Set<CoreKeyRole>,
    val notBeforeEpochSeconds: Long,
    val notAfterEpochSeconds: Long,
) {
    fun isActiveAt(nowEpochSeconds: Long): Boolean =
        nowEpochSeconds in notBeforeEpochSeconds until notAfterEpochSeconds
}

@Serializable
data class CoreKeyRingDocument(
    val formatVersion: Int,
    val keyRingVersion: Long,
    val issuedAtEpochSeconds: Long,
    val expiresAtEpochSeconds: Long,
    val keys: List<CorePublicKeyEntry>,
    val revokedKeyIds: Set<String> = emptySet(),
)

data class CoreRootKey(
    val keyId: String,
    val algorithm: CoreKeyAlgorithm = CoreKeyAlgorithm.ECDSA_P256,
    val publicKeyBase64: String,
    val isBackupRoot: Boolean = false,
)

class CoreVerificationException(
    val reason: CoreVerificationFailure,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

enum class CoreVerificationFailure {
    INVALID_SIGNATURE,
    UNKNOWN_KEY,
    KEY_REVOKED,
    KEY_EXPIRED,
    INSUFFICIENT_KEY_ROLE,
    MALFORMED_DOCUMENT,
    UNSUPPORTED_FORMAT,
    PACKAGE_MISMATCH,
    DISTRIBUTION_MISMATCH,
    MODULE_MISMATCH,
    CHANNEL_MISMATCH,
    POINTER_EXPIRED,
    ROLLBACK_DETECTED,
    REVISION_REPLAY_ALTERED,
    MANIFEST_HASH_MISMATCH,
    INCOMPATIBLE_APK,
    UNSUPPORTED_HOST_API,
    UNSUPPORTED_ABI,
    UNSUPPORTED_MIN_API,
    ARTIFACT_DENIED,
    INVALID_ARTIFACT_METADATA,
    OUTSIDE_ROLLOUT,
    UNTRUSTED_URL,
}

/**
 * Detached signature verifier supporting ECDSA P-256 (SHA256withECDSA, available on Android API 26-37
 * and JVM 17) and Ed25519 where the platform JCA provider supports it.
 * Always verifies exact raw bytes BEFORE any JSON parsing.
 */
internal object CoreDetachedCrypto {
    const val MAX_SIGNATURE_BYTES = 1024
    const val MAX_KEYRING_BYTES = 64 * 1024
    private const val ECDSA_ALGORITHM = "SHA256withECDSA"
    private val BASE64_PATTERN = Regex("^[A-Za-z0-9+/=_-]+$")

    fun parsePublicKey(algorithm: CoreKeyAlgorithm, publicKeyBase64: String): PublicKey {
        if (publicKeyBase64.isBlank()) {
            throw CoreVerificationException(
                CoreVerificationFailure.INVALID_SIGNATURE,
                "Public key is blank",
            )
        }
        val encoded = decodeBase64Flexible(publicKeyBase64.trim())
            ?: throw CoreVerificationException(
                CoreVerificationFailure.INVALID_SIGNATURE,
                "Public key is not valid Base64",
            )
        return when (algorithm) {
            CoreKeyAlgorithm.ECDSA_P256 -> {
                val key = try {
                    KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))
                } catch (error: Exception) {
                    throw CoreVerificationException(
                        CoreVerificationFailure.INVALID_SIGNATURE,
                        "Invalid ECDSA P-256 public key",
                        error,
                    )
                }
                if (key !is ECPublicKey || !key.isSecp256r1()) {
                    throw CoreVerificationException(
                        CoreVerificationFailure.INVALID_SIGNATURE,
                        "EC public key must use secp256r1 (P-256)",
                    )
                }
                key
            }
            CoreKeyAlgorithm.ED25519 -> {
                try {
                    KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(encoded))
                } catch (error: Exception) {
                    throw CoreVerificationException(
                        CoreVerificationFailure.INVALID_SIGNATURE,
                        "Ed25519 key parsing failed on this runtime",
                        error,
                    )
                }
            }
        }
    }

    fun verifyDetached(
        payload: ByteArray,
        signatureBytes: ByteArray,
        algorithm: CoreKeyAlgorithm,
        publicKey: PublicKey,
        maxPayloadBytes: Int,
        label: String,
    ) {
        if (payload.isEmpty() || payload.size > maxPayloadBytes) {
            throw CoreVerificationException(
                CoreVerificationFailure.INVALID_SIGNATURE,
                "$label payload size is invalid",
            )
        }
        if (signatureBytes.isEmpty() || signatureBytes.size > MAX_SIGNATURE_BYTES) {
            throw CoreVerificationException(
                CoreVerificationFailure.INVALID_SIGNATURE,
                "$label signature size is invalid",
            )
        }
        val trimmed = signatureBytes.decodeToString().trim()
        if (trimmed.isEmpty() || !BASE64_PATTERN.matches(trimmed)) {
            throw CoreVerificationException(
                CoreVerificationFailure.INVALID_SIGNATURE,
                "$label signature contains invalid characters",
            )
        }
        val rawSig = decodeBase64Flexible(trimmed)
            ?: throw CoreVerificationException(
                CoreVerificationFailure.INVALID_SIGNATURE,
                "$label signature is not valid Base64",
            )
        val jcaAlg = when (algorithm) {
            CoreKeyAlgorithm.ECDSA_P256 -> ECDSA_ALGORITHM
            CoreKeyAlgorithm.ED25519 -> "Ed25519"
        }
        val ok = try {
            Signature.getInstance(jcaAlg).run {
                initVerify(publicKey)
                update(payload)
                verify(rawSig)
            }
        } catch (error: Exception) {
            throw CoreVerificationException(
                CoreVerificationFailure.INVALID_SIGNATURE,
                "Failed to verify $label signature",
                error,
            )
        }
        if (!ok) {
            throw CoreVerificationException(
                CoreVerificationFailure.INVALID_SIGNATURE,
                "$label detached signature mismatch",
            )
        }
    }

    private fun decodeBase64Flexible(value: String): ByteArray? =
        runCatching {
            if ('-' in value || '_' in value) {
                Base64.getUrlDecoder().decode(value)
            } else {
                Base64.getDecoder().decode(value)
            }
        }.getOrNull()

    private fun ECPublicKey.isSecp256r1(): Boolean {
        val expected = AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec("secp256r1"))
            getParameterSpec(ECParameterSpec::class.java)
        }
        return params.curve == expected.curve &&
            params.generator == expected.generator &&
            params.order == expected.order &&
            params.cofactor == expected.cofactor
    }
}

/**
 * Trusted key hierarchy for the Direct core module channel (Plan Section 4.1).
 * Keeps root + backup root built into the APK, and verifies signed release key rings
 * with explicit roles, expiry, monotonic version, and revocation.
 */
class CoreTrustedKeyRing(
    private val primaryRoot: CoreRootKey,
    private val backupRoot: CoreRootKey? = null,
    initialReleaseKeys: List<CorePublicKeyEntry> = emptyList(),
    initialRevokedKeyIds: Set<String> = emptySet(),
    initialKeyRingVersion: Long = 0L,
    initialDigest: String? = null,
    private val persistVersion: (Long, String, Set<String>) -> Unit = { _, _, _ -> },

) {
    private val lock = Any()
    private val parsedPrimaryRoot = CoreDetachedCrypto.parsePublicKey(
        primaryRoot.algorithm,
        primaryRoot.publicKeyBase64,
    )
    private val parsedBackupRoot = backupRoot?.let {
        CoreDetachedCrypto.parsePublicKey(it.algorithm, it.publicKeyBase64)
    }

    private var digest = initialDigest
    private var ringExpiry = Long.MAX_VALUE
    private var currentVersion: Long = initialKeyRingVersion
    private var releaseKeys: Map<String, ParsedReleaseKey> =
        initialReleaseKeys.associate { it.keyId to parseReleaseKey(it) }
    private var revokedKeyIds: Set<String> = initialRevokedKeyIds.toSet()

    private data class ParsedReleaseKey(
        val entry: CorePublicKeyEntry,
        val algorithm: CoreKeyAlgorithm,
        val publicKey: PublicKey,
    )

    val version: Long
        get() = synchronized(lock) { currentVersion }

    val revokedIds: Set<String>
        get() = synchronized(lock) { revokedKeyIds }

    /**
     * Verifies and applies a signed release key ring update signed by either primary or backup root.
     * Signature verification ALWAYS runs over exact raw bytes BEFORE JSON parsing.
     */
    fun applySignedKeyRingUpdate(
        documentBytes: ByteArray,
        signatureBytes: ByteArray,
        signerKeyId: String,
        nowEpochSeconds: Long = Instant.now().epochSecond,
    ): CoreKeyRingDocument {
        val (rootAlg, rootPub) = resolveRootKey(signerKeyId)
        CoreDetachedCrypto.verifyDetached(
            payload = documentBytes,
            signatureBytes = signatureBytes,
            algorithm = rootAlg,
            publicKey = rootPub,
            maxPayloadBytes = CoreDetachedCrypto.MAX_KEYRING_BYTES,
            label = "Core key ring",
        )
        val doc = try {
            STRICT_JSON.decodeFromString(CoreKeyRingDocument.serializer(), documentBytes.decodeToString())
        } catch (error: Exception) {
            throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Malformed core key ring JSON",
                error,
            )
        }
        if (doc.formatVersion != SUPPORTED_KEYRING_FORMAT_VERSION) {
            throw CoreVerificationException(
                CoreVerificationFailure.UNSUPPORTED_FORMAT,
                "Unsupported key ring formatVersion: ${doc.formatVersion}",
            )
        }
        if (doc.issuedAtEpochSeconds > nowEpochSeconds + MAX_CLOCK_SKEW_SECONDS ||
            doc.expiresAtEpochSeconds <= nowEpochSeconds ||
            doc.expiresAtEpochSeconds <= doc.issuedAtEpochSeconds ||
            doc.expiresAtEpochSeconds - doc.issuedAtEpochSeconds > MAX_KEYRING_LIFETIME_SECONDS
        ) {
            throw CoreVerificationException(
                CoreVerificationFailure.KEY_EXPIRED,
                "Core key ring validity window is expired or invalid",
            )
        }
        if (doc.keys.size > MAX_RELEASE_KEYS || doc.revokedKeyIds.size > MAX_REVOKED_KEYS) {
            throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Core key ring exceeds key limits",
            )
        }
        val parsedKeys = linkedMapOf<String, ParsedReleaseKey>()
        for (entry in doc.keys) {
            if (!KEY_ID_REGEX.matches(entry.keyId)) {
                throw CoreVerificationException(
                    CoreVerificationFailure.MALFORMED_DOCUMENT,
                    "Invalid release keyId format",
                )
            }
            if (CoreKeyRole.KEY_ROTATION in entry.roles) {
                throw CoreVerificationException(
                    CoreVerificationFailure.INSUFFICIENT_KEY_ROLE,
                    "Delegated release key cannot claim root KEY_ROTATION role",
                )
            }
            if (entry.roles.isEmpty()) {
                throw CoreVerificationException(
                    CoreVerificationFailure.MALFORMED_DOCUMENT,
                    "Release key must declare at least one role",
                )
            }
            if (entry.notAfterEpochSeconds <= entry.notBeforeEpochSeconds) {
                throw CoreVerificationException(
                    CoreVerificationFailure.MALFORMED_DOCUMENT,
                    "Release key validity range is invalid",
                )
            }
            if (parsedKeys.put(entry.keyId, parseReleaseKey(entry)) != null) {
                throw CoreVerificationException(
                    CoreVerificationFailure.MALFORMED_DOCUMENT,
                    "Duplicate release keyId in key ring",
                )
            }
        }

        synchronized(lock) {
            if (doc.keyRingVersion < currentVersion) {
                throw CoreVerificationException(
                    CoreVerificationFailure.ROLLBACK_DETECTED,
                    "Core key ring version rollback (${doc.keyRingVersion} < $currentVersion)",
                )
            }
            val nextDigest = CoreManifestVerifier.sha256Hex(documentBytes)
            if (doc.keyRingVersion == currentVersion && digest != null && digest != nextDigest) {
                throw CoreVerificationException(CoreVerificationFailure.REVISION_REPLAY_ALTERED, "Key ring changed without rotation")
            }
            val revoked = revokedKeyIds + doc.revokedKeyIds
            if (digest != nextDigest) persistVersion(doc.keyRingVersion, nextDigest, revoked)
            digest = nextDigest
            ringExpiry = doc.expiresAtEpochSeconds
            currentVersion = doc.keyRingVersion
            revokedKeyIds = revoked
            releaseKeys = parsedKeys.filterKeys { it !in revokedKeyIds }
        }
        return doc
    }

    /**
     * Verifies exact raw bytes against a non-revoked, time-valid release key holding [requiredRole].
     * A freshness/channel-pointer key CANNOT satisfy [CoreKeyRole.MANIFEST_RELEASE].
     */
    fun verifyForRole(
        keyId: String,
        requiredRole: CoreKeyRole,
        payload: ByteArray,
        signatureBytes: ByteArray,
        maxPayloadBytes: Int,
        nowEpochSeconds: Long,
        label: String,
    ) {
        require(requiredRole != CoreKeyRole.KEY_ROTATION) {
            "KEY_ROTATION verification must use root keys"
        }
        val parsed = synchronized(lock) {
            if (nowEpochSeconds >= ringExpiry) {
                throw CoreVerificationException(CoreVerificationFailure.KEY_EXPIRED, "Expired release key ring")
            }
            if (keyId in revokedKeyIds) {
                throw CoreVerificationException(
                    CoreVerificationFailure.KEY_REVOKED,
                    "Release key $keyId has been revoked",
                )
            }
            releaseKeys[keyId] ?: throw CoreVerificationException(
                CoreVerificationFailure.UNKNOWN_KEY,
                "Release key $keyId is not in the trusted key ring",
            )
        }
        if (requiredRole !in parsed.entry.roles) {
            throw CoreVerificationException(
                CoreVerificationFailure.INSUFFICIENT_KEY_ROLE,
                "Release key $keyId lacks required role $requiredRole",
            )
        }
        if (!parsed.entry.isActiveAt(nowEpochSeconds)) {
            throw CoreVerificationException(
                CoreVerificationFailure.KEY_EXPIRED,
                "Release key $keyId is outside its validity window",
            )
        }
        CoreDetachedCrypto.verifyDetached(
            payload = payload,
            signatureBytes = signatureBytes,
            algorithm = parsed.algorithm,
            publicKey = parsed.publicKey,
            maxPayloadBytes = maxPayloadBytes,
            label = label,
        )
    }

    private fun resolveRootKey(signerKeyId: String): Pair<CoreKeyAlgorithm, PublicKey> {
        if (signerKeyId == primaryRoot.keyId) {
            return primaryRoot.algorithm to parsedPrimaryRoot
        }
        if (backupRoot != null && parsedBackupRoot != null && signerKeyId == backupRoot.keyId) {
            return backupRoot.algorithm to parsedBackupRoot
        }
        throw CoreVerificationException(
            CoreVerificationFailure.UNKNOWN_KEY,
            "Unknown root key: $signerKeyId",
        )
    }

    private fun parseReleaseKey(entry: CorePublicKeyEntry): ParsedReleaseKey {
        val alg = CoreKeyAlgorithm.fromWireName(entry.algorithm)
            ?: throw CoreVerificationException(
                CoreVerificationFailure.MALFORMED_DOCUMENT,
                "Unsupported key algorithm: ${entry.algorithm}",
            )
        val pub = CoreDetachedCrypto.parsePublicKey(alg, entry.publicKeyBase64)
        return ParsedReleaseKey(entry, alg, pub)
    }

    companion object {
        const val SUPPORTED_KEYRING_FORMAT_VERSION = 1
        private const val MAX_CLOCK_SKEW_SECONDS = 5L * 60
        private const val MAX_KEYRING_LIFETIME_SECONDS = 366L * 24 * 60 * 60
        private const val MAX_RELEASE_KEYS = 32
        private const val MAX_REVOKED_KEYS = 256
        private val KEY_ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
        private val STRICT_JSON = Json {
            ignoreUnknownKeys = false
            isLenient = false
            explicitNulls = false
        }
    }
}
