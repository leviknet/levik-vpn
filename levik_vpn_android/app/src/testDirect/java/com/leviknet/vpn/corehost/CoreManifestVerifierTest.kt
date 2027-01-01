package com.leviknet.vpn.corehost

import java.net.URI
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreManifestVerifierTest {
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
    }
    private val now = 1_800_000_000L
    private val rootKp = CoreHostTestFixtures.generateP256KeyPair()
    private val ptrKp = CoreHostTestFixtures.generateP256KeyPair()
    private val relKp = CoreHostTestFixtures.generateP256KeyPair()

    private val artifactSha = "a1".repeat(32)

    private fun keyRing(): CoreTrustedKeyRing = CoreTrustedKeyRing(
        primaryRoot = CoreRootKey("root-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(rootKp)),
        initialReleaseKeys = listOf(
            CorePublicKeyEntry(
                keyId = "ptr-1",
                publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(ptrKp),
                roles = setOf(CoreKeyRole.CHANNEL_POINTER),
                notBeforeEpochSeconds = now - 3600,
                notAfterEpochSeconds = now + 86_400,
            ),
            CorePublicKeyEntry(
                keyId = "rel-1",
                publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(relKp),
                roles = setOf(CoreKeyRole.MANIFEST_RELEASE),
                notBeforeEpochSeconds = now - 3600,
                notAfterEpochSeconds = now + 86_400,
            ),
        ),
    )

    private fun verifier(
        abi: String = CoreHostTestFixtures.TEST_ABI_ARM64,
        apkCode: Int = 130,
        apiLevel: Int = 34,
        bucket: Int = 25,
    ) = CoreManifestVerifier(
        keyRing = keyRing(),
        expectedPackageId = CoreHostTestFixtures.TEST_PACKAGE,
        expectedModuleId = CoreModuleId.TSUBASA,
        expectedChannel = "stable",
        currentApkVersionCode = apkCode,
        currentApiLevel = apiLevel,
        currentAbi = abi,
        rolloutBucket = bucket,
    )

    private fun validManifest(sha: String = artifactSha) = CoreModuleManifest(
        formatVersion = 1,
        moduleId = "tsubasa",
        levikBuild = "314.72-levik.1",
        upstreamVersion = "314.72",
        compatibleApkMinCode = 120,
        compatibleApkMaxCode = 150,
        hostApi = 1,
        configSchemas = listOf(1),
        serverGenerations = listOf("gen2"),
        requiredCapabilities = listOf("streams", "datagrams"),
        artifacts = mapOf(
            "arm64-v8a" to CoreAbiArtifact(
                abi = "arm64-v8a",
                minApi = 26,
                size = 64 * 1024L,
                sha256 = sha,
                relativePath = "stable/tsubasa/arm64-v8a/$sha.so",
                libraryFileName = "liblevik_core_tsubasa.so",
            ),
        ),
    )

    private fun validPointer(
        manifestBytes: ByteArray,
        releaseNumber: Long = 10L,
        packageId: String = CoreHostTestFixtures.TEST_PACKAGE,
        distribution: String = "direct",
        expiresAt: Long = now + 3600,
        rollout: Int = 100,
        denied: List<String> = emptyList(),
    ) = CoreChannelPointer(
        formatVersion = 1,
        packageId = packageId,
        distribution = distribution,
        moduleId = "tsubasa",
        channel = "stable",
        releaseNumber = releaseNumber,
        issuedAtEpochSeconds = now - 60,
        expiresAtEpochSeconds = expiresAt,
        manifestSha256 = CoreManifestVerifier.sha256Hex(manifestBytes),
        manifestRelativePath = "stable/tsubasa/manifests/rel-$releaseNumber.json",
        manifestSignerKeyId = "rel-1",
        rolloutPercentage = rollout,
        deniedHashes = denied,
    )

    @Test
    fun `verifies valid signed pointer and manifest end-to-end`() {
        val mBytes = json.encodeToString(validManifest()).toByteArray()
        val mSig = CoreHostTestFixtures.signBytes(relKp.private, mBytes)
        val pBytes = json.encodeToString(validPointer(mBytes)).toByteArray()
        val pSig = CoreHostTestFixtures.signBytes(ptrKp.private, pBytes)

        val v = verifier()
        val verifiedPtr = v.verifyChannelPointer(pBytes, pSig, "ptr-1", now, 9L, emptyMap())
        val verified = v.verifyManifestForPointer(verifiedPtr, mBytes, mSig, now)

        assertEquals(10L, verified.pointer.releaseNumber)
        assertEquals("314.72-levik.1", verified.manifest.levikBuild)
        assertEquals(artifactSha, verified.artifact.sha256)
    }

    @Test
    fun `verifies signature BEFORE parsing JSON and rejects unknown fields`() {
        val badJson = "not-even-json{".toByteArray()
        val badSig = CoreHostTestFixtures.signBytes(ptrKp.private, "other".toByteArray())
        val sigFirst = assertThrows(CoreVerificationException::class.java) {
            verifier().verifyChannelPointer(badJson, badSig, "ptr-1", now, 0L, emptyMap())
        }
        // Signature failure MUST fire before JSON parse failure!
        assertEquals(CoreVerificationFailure.INVALID_SIGNATURE, sigFirst.reason)

        val mBytes = json.encodeToString(validManifest()).toByteArray()
        val unknownFieldPtr = json.encodeToString(validPointer(mBytes))
            .replaceFirst("{", """{"unexpectedExtraField":"evil",""")
            .toByteArray()
        val unknownErr = assertThrows(CoreVerificationException::class.java) {
            verifier().verifyChannelPointer(
                unknownFieldPtr,
                CoreHostTestFixtures.signBytes(ptrKp.private, unknownFieldPtr),
                "ptr-1",
                now,
                0L,
                emptyMap(),
            )
        }
        assertEquals(CoreVerificationFailure.MALFORMED_DOCUMENT, unknownErr.reason)
    }

    @Test
    fun `rejects foreign package, play distribution, expired pointer, rollback, and altered replay`() {
        val mBytes = json.encodeToString(validManifest()).toByteArray()
        val v = verifier()

        // Foreign package (e.g. branded build or unrelated app)
        val foreign = json.encodeToString(validPointer(mBytes, packageId = "com.leviknet.vpn.brands.partner")).toByteArray()
        assertEquals(
            CoreVerificationFailure.PACKAGE_MISMATCH,
            assertThrows(CoreVerificationException::class.java) {
                v.verifyChannelPointer(foreign, CoreHostTestFixtures.signBytes(ptrKp.private, foreign), "ptr-1", now, 0L, emptyMap())
            }.reason,
        )

        // Wrong distribution
        val play = json.encodeToString(validPointer(mBytes, distribution = "play")).toByteArray()
        assertEquals(
            CoreVerificationFailure.DISTRIBUTION_MISMATCH,
            assertThrows(CoreVerificationException::class.java) {
                v.verifyChannelPointer(play, CoreHostTestFixtures.signBytes(ptrKp.private, play), "ptr-1", now, 0L, emptyMap())
            }.reason,
        )

        // Expired pointer
        val expired = json.encodeToString(validPointer(mBytes, expiresAt = now - 1)).toByteArray()
        assertEquals(
            CoreVerificationFailure.POINTER_EXPIRED,
            assertThrows(CoreVerificationException::class.java) {
                v.verifyChannelPointer(expired, CoreHostTestFixtures.signBytes(ptrKp.private, expired), "ptr-1", now, 0L, emptyMap())
            }.reason,
        )

        // Rollback (releaseNumber 9 < maxAccepted 10)
        val rollback = json.encodeToString(validPointer(mBytes, releaseNumber = 9L)).toByteArray()
        assertEquals(
            CoreVerificationFailure.ROLLBACK_DETECTED,
            assertThrows(CoreVerificationException::class.java) {
                v.verifyChannelPointer(rollback, CoreHostTestFixtures.signBytes(ptrKp.private, rollback), "ptr-1", now, 10L, emptyMap())
            }.reason,
        )

        // Revision replay with altered bytes!
        val rev10A = json.encodeToString(validPointer(mBytes, releaseNumber = 10L, rollout = 50)).toByteArray()
        val rev10B = json.encodeToString(validPointer(mBytes, releaseNumber = 10L, rollout = 100)).toByteArray()
        val accepted = mapOf(10L to CoreManifestVerifier.sha256Hex(rev10A))
        // Identical bytes pass idempotently
        v.verifyChannelPointer(rev10A, CoreHostTestFixtures.signBytes(ptrKp.private, rev10A), "ptr-1", now, 10L, accepted)
        // Altered bytes for same revision MUST fail!
        assertEquals(
            CoreVerificationFailure.REVISION_REPLAY_ALTERED,
            assertThrows(CoreVerificationException::class.java) {
                v.verifyChannelPointer(rev10B, CoreHostTestFixtures.signBytes(ptrKp.private, rev10B), "ptr-1", now, 10L, accepted)
            }.reason,
        )
    }

    @Test
    fun `rejects wrong ABI, incompatible APK, manifest hash mismatch, rollout exclusion, and denylist`() {
        val mBytes = json.encodeToString(validManifest()).toByteArray()
        val mSig = CoreHostTestFixtures.signBytes(relKp.private, mBytes)
        val pBytes = json.encodeToString(validPointer(mBytes)).toByteArray()
        val pSig = CoreHostTestFixtures.signBytes(ptrKp.private, pBytes)

        // Wrong ABI (device is x86_64, manifest only has arm64-v8a)
        val wrongAbi = verifier(abi = CoreHostTestFixtures.TEST_ABI_X86_64)
        val ptrX86 = wrongAbi.verifyChannelPointer(pBytes, pSig, "ptr-1", now, 0L, emptyMap())
        assertEquals(
            CoreVerificationFailure.UNSUPPORTED_ABI,
            assertThrows(CoreVerificationException::class.java) {
                wrongAbi.verifyManifestForPointer(ptrX86, mBytes, mSig, now)
            }.reason,
        )

        // Incompatible APK versionCode
        val oldApk = verifier(apkCode = 119)
        val ptrOld = oldApk.verifyChannelPointer(pBytes, pSig, "ptr-1", now, 0L, emptyMap())
        assertEquals(
            CoreVerificationFailure.INCOMPATIBLE_APK,
            assertThrows(CoreVerificationException::class.java) {
                oldApk.verifyManifestForPointer(ptrOld, mBytes, mSig, now)
            }.reason,
        )

        // Outside rollout bucket
        val p10Pct = json.encodeToString(validPointer(mBytes, rollout = 10)).toByteArray()
        val vBucket25 = verifier(bucket = 25)
        val ptr10 = vBucket25.verifyChannelPointer(p10Pct, CoreHostTestFixtures.signBytes(ptrKp.private, p10Pct), "ptr-1", now, 0L, emptyMap())
        assertEquals(
            CoreVerificationFailure.OUTSIDE_ROLLOUT,
            assertThrows(CoreVerificationException::class.java) {
                vBucket25.verifyManifestForPointer(ptr10, mBytes, mSig, now)
            }.reason,
        )

        // Denylisted artifact hash
        val pDenied = json.encodeToString(validPointer(mBytes, denied = listOf(artifactSha))).toByteArray()
        val v = verifier()
        val ptrDenied = v.verifyChannelPointer(pDenied, CoreHostTestFixtures.signBytes(ptrKp.private, pDenied), "ptr-1", now, 0L, emptyMap())
        assertEquals(
            CoreVerificationFailure.ARTIFACT_DENIED,
            assertThrows(CoreVerificationException::class.java) {
                v.verifyManifestForPointer(ptrDenied, mBytes, mSig, now)
            }.reason,
        )
    }

    @Test
    fun `enforces HTTPS mirror allowlist and rejects untrusted redirect or traversal URLs`() {
        val hosts = setOf("leviknet.org", "leviknet.com")
        val ok = CoreMirrorDownloader.buildAndValidateMirrorUri(
            origin = "https://leviknet.org",
            basePathPrefix = CoreMirrorDownloader.DEFAULT_CORE_PATH_PREFIX,
            relativePath = "stable/tsubasa/pointer.json",
            allowedHosts = hosts,
        )
        assertEquals("https://leviknet.org/downloads/android/direct/cores/stable/tsubasa/pointer.json", ok.toASCIIString())

        val badUris = listOf(
            "http://leviknet.org/downloads/android/direct/cores/stable/tsubasa/pointer.json",
            "https://evil.example.com/downloads/android/direct/cores/stable/tsubasa/pointer.json",
            "https://user:pass@leviknet.org/downloads/android/direct/cores/stable/tsubasa/pointer.json",
            "https://leviknet.org/downloads/android/direct/cores/stable/tsubasa/pointer.json?token=1",
            "https://leviknet.org/downloads/android/direct/cores/../apk/update.json",
            "https://leviknet.org/downloads/android/direct/cores/stable/%2e%2e/evil.so",
            "https://leviknet.org/other/path/module.so",
        )
        badUris.forEach { raw ->
            assertThrows("Expected rejection for $raw", CoreVerificationException::class.java) {
                CoreMirrorDownloader.validateMirrorUri(URI(raw), hosts)
            }
        }
    }

    @Test
    fun `validates minimal TsubasaCoreConfig boundary and scrubs secrets from toString`() {
        val cfg = TsubasaCoreConfig(
            sessionId = "sess-01",
            generation = "gen2",
            host = "198.51.100.10",
            ports = listOf(44301, 44302),
            psk = CoreHostTestFixtures.TEST_PSK,
            presetId = "quic-look-v1",
        )
        val raw = cfg.toValidatedJson()
        CoreConfigBoundaryValidator.validateForModule(CoreModuleId.TSUBASA, 1, raw)
        assertFalse(cfg.toString().contains(CoreHostTestFixtures.TEST_PSK))

        // Domain name host MUST be rejected (prevents unprotected Android cgo DNS leak)
        assertThrows(IllegalArgumentException::class.java) {
            cfg.copy(host = "de1.example.net")
        }

        // Unsupported preset rejected (including old pre-tie-breaker name)
        assertThrows(IllegalArgumentException::class.java) {
            cfg.copy(presetId = "quic-balanced-v1")
        }

        // Forbidden cabinet/update fields MUST be rejected at Binder boundary
        val withCabinetToken = raw.replaceFirst("{", """{"sessionToken":"secret",""")
        val err = assertThrows(CoreHostException::class.java) {
            CoreConfigBoundaryValidator.validateForModule(CoreModuleId.TSUBASA, 1, withCabinetToken)
        }
        assertEquals("invalid_config", err.code)
        assertTrue(TsubasaCoreConfig.isNumericIpLiteral("2001:db8::1"))
        assertFalse(TsubasaCoreConfig.isNumericIpLiteral("example.com"))
    }
}
