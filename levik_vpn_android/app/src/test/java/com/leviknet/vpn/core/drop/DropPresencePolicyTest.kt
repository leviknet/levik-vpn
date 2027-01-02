package com.leviknet.vpn.core.drop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DropPresencePolicyTest {
    @Test
    fun `presence cadence backs off when no peer devices exist and slows on screen off`() {
        // Before initial device list load, keep normal 60s cadence.
        assertEquals(
            60_000L,
            DropEngine.dropPresenceIntervalMs(
                loaded = false,
                hasPeers = false,
                hasOpenTransfer = false,
                interactive = true,
            ),
        )
        // Loaded with zero peer devices and no active transfer -> 10m idle backoff.
        assertEquals(
            10 * 60_000L,
            DropEngine.dropPresenceIntervalMs(
                loaded = true,
                hasPeers = false,
                hasOpenTransfer = false,
                interactive = true,
            ),
        )
        // Peers exist, screen off -> 120s.
        assertEquals(
            120_000L,
            DropEngine.dropPresenceIntervalMs(
                loaded = true,
                hasPeers = true,
                hasOpenTransfer = false,
                interactive = false,
            ),
        )
        // Peers exist, screen on -> 60s.
        assertEquals(
            60_000L,
            DropEngine.dropPresenceIntervalMs(
                loaded = true,
                hasPeers = true,
                hasOpenTransfer = false,
                interactive = true,
            ),
        )
        // Active transfer always keeps 60s even when screen is off.
        assertEquals(
            60_000L,
            DropEngine.dropPresenceIntervalMs(
                loaded = true,
                hasPeers = false,
                hasOpenTransfer = true,
                interactive = false,
            ),
        )
    }

    @Test
    fun `drop progress notification throttles rapid byte updates while keeping state changes immediate`() {
        val sample = DropTransferView(
            id = "t-1",
            sender = true,
            peerDeviceId = "peer-1",
            peerName = "Phone",
            peerPlatform = "android",
            state = DropState.ACTIVE,
            reason = null,
            fileCount = 1,
            totalBytes = 100_000L,
            files = null,
            doneBytes = 25_000L,
            bytesPerSecond = 10_000L,
            path = null,
            link = null,
            prompt = null,
            folder = null,
            saved = false,
            held = true,
            createdAtMs = 1_000L,
            finishedAtMs = null,
        )
        assertEquals(-1, dropProgressPercent(null))
        assertEquals(-1, dropProgressPercent(sample.copy(totalBytes = 0L)))
        assertEquals(25, dropProgressPercent(sample))
        assertEquals(100, dropProgressPercent(sample.copy(doneBytes = 200_000L)))

        // State/link/id transition or first notification always notifies immediately.
        assertTrue(shouldNotifyDropProgress(nowMs = 1_050L, lastNotifyAtMs = 1_000L, previousPercent = 10, nextPercent = 10, stateChanged = true))
        assertTrue(shouldNotifyDropProgress(nowMs = 1_050L, lastNotifyAtMs = 0L, previousPercent = 10, nextPercent = 10, stateChanged = false))
        // Rapid 1% tick inside 1s is suppressed.
        assertFalse(shouldNotifyDropProgress(nowMs = 1_300L, lastNotifyAtMs = 1_000L, previousPercent = 10, nextPercent = 11, stateChanged = false))
        // >= 2% jump notifies once 500ms floor passes, not earlier.
        assertFalse(shouldNotifyDropProgress(nowMs = 1_300L, lastNotifyAtMs = 1_000L, previousPercent = 10, nextPercent = 15, stateChanged = false))
        assertTrue(shouldNotifyDropProgress(nowMs = 1_500L, lastNotifyAtMs = 1_000L, previousPercent = 10, nextPercent = 12, stateChanged = false))
        // Reaching 100% notifies after 250ms floor.
        assertFalse(shouldNotifyDropProgress(nowMs = 1_200L, lastNotifyAtMs = 1_000L, previousPercent = 99, nextPercent = 100, stateChanged = false))
        assertTrue(shouldNotifyDropProgress(nowMs = 1_250L, lastNotifyAtMs = 1_000L, previousPercent = 99, nextPercent = 100, stateChanged = false))
        // Steady 1s interval notifies even on small/zero percent change.
        assertTrue(shouldNotifyDropProgress(nowMs = 2_000L, lastNotifyAtMs = 1_000L, previousPercent = 50, nextPercent = 50, stateChanged = false))
    }
}
