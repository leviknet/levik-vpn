package com.leviknet.vpn.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionCheckTest {
    private val connected = VpnSnapshot(state = VpnConnectionState.CONNECTED, serverId = "current")

    @Test fun smartAutoPublishesAnAcknowledgedDownloadForTheExactNewMain() {
        val switching = connected.checked(InternetCheck.BLOCKED).copy(
            serverId = "new", hotSwitch = HotSwitchSnapshot(HotSwitchPhase.PREPARING, "new", "New"),
        )
        assertEquals(InternetCheck.CHECKING, switching.connectionCheck())
        val applied = switching.verifiedAutomaticSwitch("new", saved = true)
        assertEquals(InternetCheck.VERIFIED, applied.connectionCheck())
        assertNull(applied.hotSwitch)
        assertNull(applied.trafficBlockedServerId)
        val unsaved = switching.verifiedAutomaticSwitch("new", saved = false)
        assertEquals(InternetCheck.VERIFIED, unsaved.connectionCheck())
        assertEquals(false, unsaved.hotSwitch?.preferenceSaved)
    }

    @Test fun staleFailedOrUncertainSwitchCannotVerifyAnotherConnection() {
        val pending = connected.copy(hotSwitch = HotSwitchSnapshot(HotSwitchPhase.PREPARING, "current"))
        for (invalid in listOf(
            pending.copy(serverId = "previous"),
            pending.copy(hotSwitch = null),
            pending.copy(hotSwitch = HotSwitchSnapshot(HotSwitchPhase.PREPARING, "other")),
            pending.copy(hotSwitch = HotSwitchSnapshot(HotSwitchPhase.FAILED, "current")),
            pending.copy(state = VpnConnectionState.RECONNECTING),
            pending.copy(mainSelectionCertain = false),
            pending.copy(repair = RepairState.TESTING),
        )) assertEquals(invalid, invalid.verifiedAutomaticSwitch("current", saved = true))
    }

    @Test fun delayedAndroidVpnRegistrationIsRetriedLocallyAndBounded() = runTest {
        var reads = 0
        assertEquals("vpn", awaitVpnNetwork { if (++reads == 4) "vpn" else null })
        assertEquals(4, reads)
        reads = 0
        assertNull(awaitVpnNetwork<String> { reads++; null })
        assertEquals(6, reads)
        reads = 0
        assertEquals("ready", awaitVpnNetwork { reads++; "ready" })
        assertEquals(1, reads)
    }

    @Test fun queuedSelectionNeverRestartsAfterOffOrSwitchesAcrossARepair() {
        val start = connected.copy(ownerGeneration = 11L, ownerActive = true, subscriptionId = "access", routeRevision = 42L)
        fun allowed(next: VpnSnapshot) = next.permitsMeasuredSwitch(start.ownerGeneration, start.routeRevision)
        assertTrue(allowed(start))
        assertFalse(allowed(start.copy(ownerGeneration = 12L)))
        assertFalse(allowed(start.copy(state = VpnConnectionState.STOPPING)))
        assertFalse(allowed(start.copy(state = VpnConnectionState.DISCONNECTED)))
        assertFalse(allowed(start.copy(state = VpnConnectionState.RECONNECTING)))
        assertFalse(allowed(start.copy(mainSelectionCertain = false)))
        assertFalse(allowed(start.copy(hotSwitch = HotSwitchSnapshot(HotSwitchPhase.PREPARING, "other"))))
        val repairing = start.copy(repair = RepairState.TESTING)
        assertFalse(allowed(repairing))
        assertFalse(allowed(start.copy(routeRevision = start.nextRouteRevision(repairing))))
        assertFalse(allowed(start.copy(routeRevision = start.nextRouteRevision(start.copy(state = VpnConnectionState.STOPPING)))))
        assertTrue(allowed(start.copy(routeRevision = start.nextRouteRevision(start.copy(downloadedBytes = 512)))))
    }

    @Test fun measuredSwitchWaitsForDebouncedNetworkHandover() {
        val changes = NetworkChangeCoordinator<String>()
        assertFalse(changes.hasPendingHandover())
        val revision = requireNotNull(changes.begin(1L, "new-network", immediate = false))
        assertTrue(changes.hasPendingHandover())
        changes.cancelPendingDebounce(revision)
        assertFalse(changes.hasPendingHandover())
    }

    @Test fun startupDoesNotMeanVerifiedAndARecoveryClearsTheFailure() {
        assertEquals(InternetCheck.UNKNOWN, connected.connectionCheck())
        val failed = connected.checked(InternetCheck.BLOCKED)
        assertEquals("current", failed.trafficBlockedServerId)
        assertEquals(InternetCheck.BLOCKED, failed.connectionCheck())
        assertEquals(InternetCheck.CHECKING, failed.copy(repair = RepairState.TESTING).connectionCheck())
        val verified = failed.checked(InternetCheck.VERIFIED)
        assertNull(verified.trafficBlockedServerId)
        assertEquals(InternetCheck.VERIFIED, verified.connectionCheck())
        assertEquals(InternetCheck.UNKNOWN, verified.copy(mainSelectionCertain = false).connectionCheck())
        assertEquals(InternetCheck.OFFLINE, verified.checked(InternetCheck.OFFLINE).connectionCheck())
        assertNull(verified.copy(state = VpnConnectionState.DISCONNECTED).connectionCheck())
        assertNull(verified.copy(engine = TunnelEngineKind.LEVIK_GAME).connectionCheck())
    }

    @Test fun verifyExactlyOnceBeforePublishingTheReplacement() = runTest {
        val writes = mutableListOf<String>()
        val confirmed = mutableListOf<String>()
        val owner = HotSwitchMainOwner("a", setOf("a", "b"), { true },
            { id, _, write -> write(); writes += id }, { confirmed += it })
        val applied = owner.select("b", { true }, verifyTraffic = {
            writes += "check"
            assertTrue(confirmed.isEmpty())
            true
        })
        assertEquals(HotSwitchMainOwner.Outcome.APPLIED, applied.outcome)
        assertEquals(listOf("b", "check"), writes)
        assertEquals(listOf("b"), confirmed)
    }

    @Test fun failedOrStaleVerificationRestoresOriginalSelection() = runTest {
        for (invalidated in listOf(false, true)) {
            val writes = mutableListOf<String>()
            val owner = HotSwitchMainOwner("a", setOf("a", "b"), { true },
                { id, _, write -> write(); writes += id })
            owner.select("b", { true }, verifyTraffic = {
                if (invalidated) owner.invalidate()
                invalidated
            })
            assertEquals(listOf("b", "a"), writes)
            assertEquals("a", owner.currentId)
            assertTrue(owner.certain)
        }
    }

    @Test fun cancelWhileCheckingCompensatesAndNoFurtherServerIsTried() = runTest {
        val checking = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val owner = HotSwitchMainOwner("a", setOf("a", "b", "c"), { true },
            { id, _, write -> write(); writes += id })
        val attempt = async { owner.select("b", { true }, verifyTraffic = {
            checking.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }) }
        checking.await()
        attempt.cancel()
        attempt.join()
        assertEquals(listOf("b", "a"), writes)
        assertEquals("a", owner.currentId)
        assertTrue(owner.certain)
    }
}
