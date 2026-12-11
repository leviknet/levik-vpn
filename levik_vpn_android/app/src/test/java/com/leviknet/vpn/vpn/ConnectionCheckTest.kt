package com.leviknet.vpn.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionCheckTest {
    private val connected = VpnSnapshot(state = VpnConnectionState.CONNECTED, serverId = "current")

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
