package com.leviknet.vpn.data

import com.leviknet.vpn.vpn.TsubasaEndpoint
import com.leviknet.vpn.vpn.TsubasaEndpointRole
import com.leviknet.vpn.vpn.TsubasaLocation
import com.leviknet.vpn.vpn.TsubasaProfileBlock
import com.leviknet.vpn.vpn.TsubasaProfileState
import java.time.Instant
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TsubasaAssignmentStoreTest {
    @Test fun revocationKeepsBoundRevisionWithoutSecrets() {
        val receipt = TsubasaCacheUpdateResult.Revoked(3).receipt(ownerA, deviceA, subA)
        assertEquals(3L, TsubasaAssignmentPolicy.bindOrWipe(receipt, ownerA, deviceA, subA)?.lastConfirmedRevision)
        assertNull(receipt.active)
        assertNull(receipt.pendingOverlap)
        assertNull(TsubasaAssignmentPolicy.bindOrWipe(receipt, ownerA, deviceB, subA))
        assertNull(TsubasaAssignmentPolicy.bindOrWipe(receipt, ownerA, deviceA, "other"))
    }

    private val now = Instant.parse("2027-01-01T12:00:00Z")
    private val ownerA = "a".repeat(64)
    private val ownerB = "b".repeat(64)
    private val deviceA = "1".repeat(64)
    private val deviceB = "2".repeat(64)
    private val subA = "sub-1"
    private val psk1 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 1 })
    private val psk2 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 2 })

    private fun compat(
        working: Set<String> = setOf("gen2"),
        fallback: Set<String> = emptySet(),
        staged: Set<String> = emptySet(),
        deniedHashes: Set<String> = emptySet(),
    ) = TsubasaModuleCompatibility(
        workingGenerations = working,
        fallbackGenerations = fallback,
        stagedCandidateGenerations = staged,
        supportsEndpoint = { gen, _ -> gen in working || gen in fallback || gen in staged },
        isModuleHashDenied = { it in deniedHashes },
    )

    private fun endpoint(id: String, generation: String = "gen2", secret: String = psk1, expiresAt: String = "2027-01-02T12:00:00Z") =
        TsubasaEndpoint(
            assignmentId = id,
            role = TsubasaEndpointRole.PRIMARY,
            host = "198.51.100.10",
            ports = listOf(44301),
            generation = generation,
            requiredCapabilities = listOf("streams", "datagrams"),
            credentialId = "cred_$id",
            secret = secret,
            expiresAt = expiresAt,
            presetId = "balanced-v1",
        )

    private fun block(
        state: TsubasaProfileState,
        revision: Long,
        endpoints: List<TsubasaEndpoint> = emptyList(),
        validUntil: String? = if (state == TsubasaProfileState.READY) "2027-01-02T12:00:00Z" else null,
        deviceId: String = deviceA,
    ) = TsubasaProfileBlock(
        schema = 1,
        state = state,
        revision = revision,
        validUntil = validUntil,
        deviceId = deviceId,
        locations = if (endpoints.isEmpty()) emptyList() else listOf(
            TsubasaLocation("de-fra", "DE", "Germany", "de1.example.net", 443, endpoints),
        ),
    )

    @Test
    fun `owner switch, device mismatch, and revoked state wipe cached assignments immediately`() {
        val ready = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = null,
            owner = ownerA,
            deviceId = deviceA,
            subscriptionId = subA,
            incoming = block(TsubasaProfileState.READY, revision = 10, endpoints = listOf(endpoint("asgn-1"))),
            malformed = false,
            compatibility = compat(),
            now = now,
        ) as TsubasaCacheUpdateResult.Retained
        val saved = requireNotNull(ready.cache)
        assertEquals(10L, saved.lastConfirmedRevision)
        assertEquals("asgn-1", ready.effective!!.locations.single().endpoints.single().assignmentId)

        // Owner switch wipes binding
        assertNull(TsubasaAssignmentPolicy.bindOrWipe(saved, ownerB, deviceA, subA))
        // Device mismatch wipes binding
        assertNull(TsubasaAssignmentPolicy.bindOrWipe(saved, ownerA, deviceB, subA))
        // Different subscription wipes binding
        assertNull(TsubasaAssignmentPolicy.bindOrWipe(saved, ownerA, deviceA, "other-sub"))

        // Authoritative REVOKED immediately triggers wipe
        val revoked = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = saved,
            owner = ownerA,
            deviceId = deviceA,
            subscriptionId = subA,
            incoming = block(TsubasaProfileState.REVOKED, revision = 11),
            malformed = false,
            compatibility = compat(),
            now = now,
        )
        assertTrue(revoked is TsubasaCacheUpdateResult.Revoked)
        assertEquals(11L, (revoked as TsubasaCacheUpdateResult.Revoked).revision)

        // Emergency revoke (revision == 0) ALSO overrides any cached assignment
        val emergencyRevoked = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = saved,
            owner = ownerA,
            deviceId = deviceA,
            subscriptionId = subA,
            incoming = block(TsubasaProfileState.REVOKED, revision = 0),
            malformed = false,
            compatibility = compat(),
            now = now,
        )
        assertTrue(emergencyRevoked is TsubasaCacheUpdateResult.Revoked)
    }

    @Test
    fun `pending unavailable malformed and stale revisions preserve valid cached assignment`() {
        val initial = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = null,
            owner = ownerA,
            deviceId = deviceA,
            subscriptionId = subA,
            incoming = block(TsubasaProfileState.READY, revision = 20, endpoints = listOf(endpoint("asgn-20"))),
            malformed = false,
            compatibility = compat(),
            now = now,
        ) as TsubasaCacheUpdateResult.Retained
        val cached = requireNotNull(initial.cache)

        // Transient UNAVAILABLE preserves unexpired assignment
        val unavailable = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = cached, owner = ownerA, deviceId = deviceA, subscriptionId = subA,
            incoming = block(TsubasaProfileState.UNAVAILABLE, revision = 21),
            malformed = false, compatibility = compat(), now = now,
        ) as TsubasaCacheUpdateResult.Retained
        assertEquals("asgn-20", unavailable.effective!!.locations.single().endpoints.single().assignmentId)

        // PENDING preserves unexpired assignment
        val pending = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = cached, owner = ownerA, deviceId = deviceA, subscriptionId = subA,
            incoming = block(TsubasaProfileState.PENDING, revision = 21),
            malformed = false, compatibility = compat(), now = now,
        ) as TsubasaCacheUpdateResult.Retained
        assertEquals("asgn-20", pending.effective!!.locations.single().endpoints.single().assignmentId)

        // Malformed incoming block preserves unexpired assignment
        val malformed = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = cached, owner = ownerA, deviceId = deviceA, subscriptionId = subA,
            incoming = null, malformed = true, compatibility = compat(), now = now,
        ) as TsubasaCacheUpdateResult.Retained
        assertEquals("asgn-20", malformed.effective!!.locations.single().endpoints.single().assignmentId)

        // Stale lower revision is ignored
        val stale = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = cached, owner = ownerA, deviceId = deviceA, subscriptionId = subA,
            incoming = block(TsubasaProfileState.READY, revision = 19, endpoints = listOf(endpoint("asgn-old", secret = psk2))),
            malformed = false, compatibility = compat(), now = now,
        ) as TsubasaCacheUpdateResult.Retained
        assertEquals("asgn-20", stale.effective!!.locations.single().endpoints.single().assignmentId)
    }

    @Test
    fun `generation overlap stages pendingOverlap and atomically commits after verified connect while denylist wins`() {
        val gen1Initial = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = null, owner = ownerA, deviceId = deviceA, subscriptionId = subA,
            incoming = block(TsubasaProfileState.READY, revision = 10, endpoints = listOf(endpoint("asgn-g1", generation = "gen1"))),
            malformed = false, compatibility = compat(working = setOf("gen1")), now = now,
        ) as TsubasaCacheUpdateResult.Retained
        val activeGen1 = requireNotNull(gen1Initial.cache)

        val transitionCompat = compat(working = setOf("gen1"), staged = setOf("gen2"))

        // Non-overlap gen2-only profile must NOT replace working gen1 pair
        val nonOverlap = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = activeGen1, owner = ownerA, deviceId = deviceA, subscriptionId = subA,
            incoming = block(TsubasaProfileState.READY, revision = 11, endpoints = listOf(endpoint("asgn-g2-only", generation = "gen2"))),
            malformed = false, compatibility = transitionCompat, now = now,
        ) as TsubasaCacheUpdateResult.Retained
        assertEquals("asgn-g1", nonOverlap.cache!!.active!!.locations.single().endpoints.single().assignmentId)
        assertNull(nonOverlap.cache.pendingOverlap)

        // Overlap profile (gen1 + gen2) stages into pendingOverlap while keeping gen1 active
        val overlap = TsubasaAssignmentPolicy.applyProfileUpdate(
            existing = activeGen1, owner = ownerA, deviceId = deviceA, subscriptionId = subA,
            incoming = block(
                TsubasaProfileState.READY,
                revision = 12,
                endpoints = listOf(
                    endpoint("asgn-g1", generation = "gen1"),
                    endpoint("asgn-g2", generation = "gen2", secret = psk2),
                ),
            ),
            malformed = false,
            compatibility = transitionCompat,
            now = now,
        ) as TsubasaCacheUpdateResult.Retained
        val stagedCache = requireNotNull(overlap.cache)
        assertEquals("asgn-g1", stagedCache.active!!.locations.single().endpoints.single().assignmentId)
        assertEquals(12L, stagedCache.pendingOverlap!!.revision)

        // Denied module hash cannot promote pendingOverlap
        val badSha = "d".repeat(64)
        val blockedCommit = TsubasaAssignmentPolicy.commitVerifiedConnection(
            cache = stagedCache,
            assignmentId = "asgn-g2",
            moduleSha256 = badSha,
            isModuleHashDenied = { it == badSha },
        )
        assertEquals(stagedCache, blockedCommit)

        // Clean verified connection promotes pendingOverlap atomically and pairs assignmentId -> moduleSha256
        val goodSha = "c".repeat(64)
        val promoted = requireNotNull(
            TsubasaAssignmentPolicy.commitVerifiedConnection(
                cache = stagedCache,
                assignmentId = "asgn-g2",
                moduleSha256 = goodSha,
            ),
        )
        assertNull(promoted.pendingOverlap)
        assertEquals(12L, promoted.active!!.revision)
        assertEquals(goodSha, promoted.active.verifiedPairings["asgn-g2"])

        // Later policy denylist of goodSha overrides cached assignment
        val afterDeny = TsubasaAssignmentPolicy.usableAssignment(
            promoted.active,
            compat(working = setOf("gen2"), deniedHashes = setOf(goodSha)),
            now,
        )
        assertNull(afterDeny)
    }

    @Test
    fun `revisionCache returns bound lastConfirmedRevision and invalidates cleanly`() {
        val revisionCache = TsubasaAssignmentRevisionCache()
        assertNull(revisionCache.get(ownerA, deviceA, subA))
        revisionCache.recordAbsent(ownerA, deviceA, subA)
        assertEquals(0L, revisionCache.get(ownerA, deviceA, subA))
        assertNull(revisionCache.get(ownerB, deviceA, subA))

        val stored = TsubasaAssignmentCache(
            owner = ownerA,
            deviceId = deviceA,
            subscriptionId = subA,
            lastConfirmedRevision = 42L,
        )
        revisionCache.record(stored)
        assertEquals(42L, revisionCache.get(ownerA, deviceA, subA))
        assertNull(revisionCache.get(ownerA, deviceB, subA))
        assertNull(revisionCache.get(ownerA, deviceA, "other-sub"))

        revisionCache.invalidate()
        assertNull(revisionCache.get(ownerA, deviceA, subA))
    }
}
