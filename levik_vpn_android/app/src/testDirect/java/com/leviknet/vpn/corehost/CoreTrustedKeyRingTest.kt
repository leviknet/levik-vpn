package com.leviknet.vpn.corehost

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTrustedKeyRingTest {
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
    }
    private val now = 1_800_000_000L

    private val primaryRootKp = CoreHostTestFixtures.generateP256KeyPair()
    private val backupRootKp = CoreHostTestFixtures.generateP256KeyPair()
    private val pointerKp = CoreHostTestFixtures.generateP256KeyPair()
    private val manifestKp = CoreHostTestFixtures.generateP256KeyPair()
    private val rotatedManifestKp = CoreHostTestFixtures.generateP256KeyPair()

    private fun newKeyRing(): CoreTrustedKeyRing = CoreTrustedKeyRing(
        primaryRoot = CoreRootKey(
            keyId = "root-primary",
            publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(primaryRootKp),
        ),
        backupRoot = CoreRootKey(
            keyId = "root-backup",
            publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(backupRootKp),
            isBackupRoot = true,
        ),
    )

    private fun keyRingDoc(
        version: Long = 1L,
        keys: List<CorePublicKeyEntry> = listOf(
            CorePublicKeyEntry(
                keyId = "ptr-1",
                publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(pointerKp),
                roles = setOf(CoreKeyRole.CHANNEL_POINTER),
                notBeforeEpochSeconds = now - 3600,
                notAfterEpochSeconds = now + 86_400,
            ),
            CorePublicKeyEntry(
                keyId = "rel-1",
                publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(manifestKp),
                roles = setOf(CoreKeyRole.MANIFEST_RELEASE),
                notBeforeEpochSeconds = now - 3600,
                notAfterEpochSeconds = now + 86_400,
            ),
        ),
        revoked: Set<String> = emptySet(),
    ) = CoreKeyRingDocument(
        formatVersion = 1,
        keyRingVersion = version,
        issuedAtEpochSeconds = now - 60,
        expiresAtEpochSeconds = now + 86_400 * 30,
        keys = keys,
        revokedKeyIds = revoked,
    )

    @Test
    fun `enforces strict role separation between channel pointer and manifest release keys`() {
        val ring = newKeyRing()
        val bytes = json.encodeToString(keyRingDoc()).toByteArray()
        ring.applySignedKeyRingUpdate(
            documentBytes = bytes,
            signatureBytes = CoreHostTestFixtures.signBytes(primaryRootKp.private, bytes),
            signerKeyId = "root-primary",
            nowEpochSeconds = now,
        )

        val payload = "{\"ok\":true}".toByteArray()
        val ptrSig = CoreHostTestFixtures.signBytes(pointerKp.private, payload)
        val relSig = CoreHostTestFixtures.signBytes(manifestKp.private, payload)

        ring.verifyForRole("ptr-1", CoreKeyRole.CHANNEL_POINTER, payload, ptrSig, 1024, now, "pointer")
        ring.verifyForRole("rel-1", CoreKeyRole.MANIFEST_RELEASE, payload, relSig, 1024, now, "manifest")

        // Pointer freshness key CANNOT sign an executable manifest!
        val ptrAsManifest = assertThrows(CoreVerificationException::class.java) {
            ring.verifyForRole("ptr-1", CoreKeyRole.MANIFEST_RELEASE, payload, ptrSig, 1024, now, "manifest")
        }
        assertEquals(CoreVerificationFailure.INSUFFICIENT_KEY_ROLE, ptrAsManifest.reason)

        // Manifest key CANNOT sign a channel pointer without CHANNEL_POINTER role!
        val relAsPtr = assertThrows(CoreVerificationException::class.java) {
            ring.verifyForRole("rel-1", CoreKeyRole.CHANNEL_POINTER, payload, relSig, 1024, now, "pointer")
        }
        assertEquals(CoreVerificationFailure.INSUFFICIENT_KEY_ROLE, relAsPtr.reason)
    }

    @Test
    fun `supports backup root rotation drill, revocation, and rejects rollback`() {
        val ring = newKeyRing()
        val v1Bytes = json.encodeToString(keyRingDoc(version = 1L)).toByteArray()
        ring.applySignedKeyRingUpdate(
            v1Bytes,
            CoreHostTestFixtures.signBytes(primaryRootKp.private, v1Bytes),
            "root-primary",
            now,
        )

        // Backup root signs v2 rotating manifest key and revoking rel-1
        val v2Doc = keyRingDoc(
            version = 2L,
            keys = listOf(
                CorePublicKeyEntry(
                    keyId = "ptr-1",
                    publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(pointerKp),
                    roles = setOf(CoreKeyRole.CHANNEL_POINTER),
                    notBeforeEpochSeconds = now - 3600,
                    notAfterEpochSeconds = now + 86_400,
                ),
                CorePublicKeyEntry(
                    keyId = "rel-2",
                    publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(rotatedManifestKp),
                    roles = setOf(CoreKeyRole.MANIFEST_RELEASE),
                    notBeforeEpochSeconds = now - 3600,
                    notAfterEpochSeconds = now + 86_400,
                ),
            ),
            revoked = setOf("rel-1"),
        )
        val v2Bytes = json.encodeToString(v2Doc).toByteArray()
        ring.applySignedKeyRingUpdate(
            v2Bytes,
            CoreHostTestFixtures.signBytes(backupRootKp.private, v2Bytes),
            "root-backup",
            now,
        )
        assertEquals(2L, ring.version)
        assertTrue("rel-1" in ring.revokedIds)

        val payload = "{\"v\":2}".toByteArray()
        val revokedErr = assertThrows(CoreVerificationException::class.java) {
            ring.verifyForRole(
                "rel-1",
                CoreKeyRole.MANIFEST_RELEASE,
                payload,
                CoreHostTestFixtures.signBytes(manifestKp.private, payload),
                1024,
                now,
                "manifest",
            )
        }
        assertEquals(CoreVerificationFailure.KEY_REVOKED, revokedErr.reason)

        ring.verifyForRole(
            "rel-2",
            CoreKeyRole.MANIFEST_RELEASE,
            payload,
            CoreHostTestFixtures.signBytes(rotatedManifestKp.private, payload),
            1024,
            now,
            "manifest",
        )

        // Attempt rollback back to v1 -> must fail
        val rollbackErr = assertThrows(CoreVerificationException::class.java) {
            ring.applySignedKeyRingUpdate(
                v1Bytes,
                CoreHostTestFixtures.signBytes(primaryRootKp.private, v1Bytes),
                "root-primary",
                now,
            )
        }
        assertEquals(CoreVerificationFailure.ROLLBACK_DETECTED, rollbackErr.reason)
    }

    @Test
    fun `rejects delegated key claiming root KEY_ROTATION role and rejects expired key`() {
        val ring = newKeyRing()
        val badRoleDoc = keyRingDoc(
            version = 1L,
            keys = listOf(
                CorePublicKeyEntry(
                    keyId = "evil-1",
                    publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(pointerKp),
                    roles = setOf(CoreKeyRole.KEY_ROTATION),
                    notBeforeEpochSeconds = now - 3600,
                    notAfterEpochSeconds = now + 86_400,
                ),
            ),
        )
        val badRoleBytes = json.encodeToString(badRoleDoc).toByteArray()
        val err = assertThrows(CoreVerificationException::class.java) {
            ring.applySignedKeyRingUpdate(
                badRoleBytes,
                CoreHostTestFixtures.signBytes(primaryRootKp.private, badRoleBytes),
                "root-primary",
                now,
            )
        }
        assertEquals(CoreVerificationFailure.INSUFFICIENT_KEY_ROLE, err.reason)

        // Expired release key check
        val expiredDoc = keyRingDoc(
            version = 1L,
            keys = listOf(
                CorePublicKeyEntry(
                    keyId = "ptr-expired",
                    publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(pointerKp),
                    roles = setOf(CoreKeyRole.CHANNEL_POINTER),
                    notBeforeEpochSeconds = now - 7200,
                    notAfterEpochSeconds = now - 10,
                ),
            ),
        )
        val expBytes = json.encodeToString(expiredDoc).toByteArray()
        ring.applySignedKeyRingUpdate(
            expBytes,
            CoreHostTestFixtures.signBytes(primaryRootKp.private, expBytes),
            "root-primary",
            now,
        )
        val payload = "{\"x\":1}".toByteArray()
        val expiredErr = assertThrows(CoreVerificationException::class.java) {
            ring.verifyForRole(
                "ptr-expired",
                CoreKeyRole.CHANNEL_POINTER,
                payload,
                CoreHostTestFixtures.signBytes(pointerKp.private, payload),
                1024,
                now,
                "pointer",
            )
        }
        assertEquals(CoreVerificationFailure.KEY_EXPIRED, expiredErr.reason)
    }
}
