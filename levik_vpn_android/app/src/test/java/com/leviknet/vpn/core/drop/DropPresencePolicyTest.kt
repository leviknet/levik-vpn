package com.leviknet.vpn.core.drop

import org.junit.Assert.assertEquals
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
}
