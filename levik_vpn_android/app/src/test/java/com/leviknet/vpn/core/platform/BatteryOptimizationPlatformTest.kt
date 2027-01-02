package com.leviknet.vpn.core.platform

import com.leviknet.vpn.vpn.VpnConnectionState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BatteryOptimizationPlatformTest {
    private val node = "n1" + "a".repeat(20)

    @Test
    fun `maintenance scheduler suspends when idle and sleeps directly until lead window`() {
        val now = 1_000_000L
        // Nothing scheduled and no legacy overload -> suspend indefinitely.
        assertNull(
            nextMaintenanceCheckDelayMs(
                nowMs = now,
                windows = emptyList(),
                connectedNodeId = node,
                legacyOverloadActive = false,
                currentNodeFull = false,
                interactive = true,
            ),
        )
        // Legacy overload on screen-off without full node -> suspend until screen on.
        assertNull(
            nextMaintenanceCheckDelayMs(
                nowMs = now,
                windows = emptyList(),
                connectedNodeId = node,
                legacyOverloadActive = true,
                currentNodeFull = false,
                interactive = false,
            ),
        )
        // Legacy overload on screen-on -> CONNECTED_EVERY_MS (60s).
        assertEquals(
            LiveLoadPolicy.CONNECTED_EVERY_MS,
            nextMaintenanceCheckDelayMs(
                nowMs = now,
                windows = emptyList(),
                connectedNodeId = node,
                legacyOverloadActive = true,
                currentNodeFull = false,
                interactive = true,
            ),
        )
        // Full node checks every FULL_RECHECK_MS even when screen is off.
        assertEquals(
            LiveLoadPolicy.FULL_RECHECK_MS,
            nextMaintenanceCheckDelayMs(
                nowMs = now,
                windows = emptyList(),
                connectedNodeId = node,
                legacyOverloadActive = true,
                currentNodeFull = true,
                interactive = false,
            ),
        )
        // Upcoming window sleeps directly until startsAt - LEAD_MS.
        val futureStart = now + ServerMaintenance.LEAD_MS + 120_000L
        val window = MaintenanceWindow(node, futureStart, futureStart + 60 * 60_000L)
        assertEquals(
            120_000L,
            nextMaintenanceCheckDelayMs(
                nowMs = now,
                windows = listOf(window),
                connectedNodeId = node,
                legacyOverloadActive = false,
                currentNodeFull = false,
                interactive = false,
            ),
        )
        // Inside lead window -> poll every 15s to catch idle gap or force deadline.
        assertEquals(
            15_000L,
            nextMaintenanceCheckDelayMs(
                nowMs = futureStart - ServerMaintenance.LEAD_MS + 1_000L,
                windows = listOf(window),
                connectedNodeId = node,
                legacyOverloadActive = false,
                currentNodeFull = false,
                interactive = false,
            ),
        )
    }

    @Test
    fun `idle meter works accurately with 30-second screen-off sampling`() {
        val meter = IdleMeter()
        val start = 1_000_000L
        meter.record(0L, start)
        assertFalse(meter.idle(start))
        // 30 seconds later with tiny keepalive traffic (< 4 KiB/s) -> idle.
        meter.record(10_000L, start + 30_000L)
        assertTrue(meter.idle(start + 30_000L))
        // 30 seconds later with heavy download (> 4 KiB/s) -> busy.
        meter.record(10_000L + 500_000L, start + 60_000L)
        assertFalse(meter.idle(start + 60_000L))
    }

    @Test
    fun `awaitDelayOrWake wakes immediately on screen-on or explicit signal`() = runTest {
        val wake = Channel<Unit>(Channel.CONFLATED)
        val interactive = MutableStateFlow(false)
        var resumed = false
        val job = launch {
            awaitDelayOrWake(
                timeoutMs = 10 * 60_000L,
                wake = wake,
                interactive = interactive,
                waitForInteractive = true,
            )
            resumed = true
        }
        runCurrent()
        assertFalse(resumed)
        advanceTimeBy(60_000L)
        runCurrent()
        assertFalse(resumed)
        interactive.value = true
        runCurrent()
        assertTrue(resumed)
        job.join()

        // Explicit wake signal while screen remains off.
        interactive.value = false
        resumed = false
        val job2 = launch {
            awaitDelayOrWake(
                timeoutMs = 10 * 60_000L,
                wake = wake,
                interactive = interactive,
                waitForInteractive = true,
            )
            resumed = true
        }
        runCurrent()
        assertFalse(resumed)
        wake.trySend(Unit)
        runCurrent()
        assertTrue(resumed)
        job2.join()
    }

    @Test
    fun `awaitElapsedRealtime catches up immediately after deep sleep on screen on or doze exit`() = runTest {
        val interactive = MutableStateFlow(false)
        val deviceIdle = MutableStateFlow(true)
        var elapsed = 1_000L
        var completed = false
        val job = launch {
            awaitElapsedRealtime(
                durationMs = 10 * 60_000L,
                interactive = interactive,
                deviceIdle = deviceIdle,
                elapsedRealtimeMs = { elapsed },
            )
            completed = true
        }
        runCurrent()
        // Rapid screen toggle before deadline must NOT return early.
        elapsed += 2 * 60_000L
        interactive.value = true
        runCurrent()
        assertFalse(completed)
        // Phone sleeps 15 minutes (boot time advances, coroutine uptime does not).
        interactive.value = false
        runCurrent()
        elapsed += 15 * 60_000L
        // User wakes screen -> returns immediately without waiting for remaining coroutine delay.
        interactive.value = true
        runCurrent()
        assertTrue(completed)
        job.join()

        // Doze exit also catches up when deadline elapsed during sleep.
        completed = false
        val job2 = launch {
            awaitElapsedRealtime(
                durationMs = 5 * 60_000L,
                interactive = interactive,
                deviceIdle = deviceIdle,
                elapsedRealtimeMs = { elapsed },
            )
            completed = true
        }
        runCurrent()
        elapsed += 6 * 60_000L
        deviceIdle.value = false
        runCurrent()
        assertTrue(completed)
        job2.join()
    }

    @Test
    fun `awaitDelayOrWake minInteractiveDelayMs ignores brief screen glances and catches up after deep sleep`() = runTest {
        val wake = Channel<Unit>(Channel.CONFLATED)
        val interactive = MutableStateFlow(false)
        var bootMs = 10_000L
        var resumed = false

        // Brief screen-on glance after 5s, then back off -> stays asleep for full timeout.
        val job1 = launch {
            awaitDelayOrWake(
                timeoutMs = 10 * 60_000L,
                wake = wake,
                interactive = interactive,
                waitForInteractive = true,
                minInteractiveDelayMs = 60_000L,
                elapsedRealtimeMs = { bootMs },
            )
            resumed = true
        }
        runCurrent()
        bootMs += 5_000L
        advanceTimeBy(5_000L)
        interactive.value = true
        runCurrent()
        assertFalse("Brief screen glance must not wake before minInteractiveDelayMs", resumed)
        bootMs += 3_000L
        advanceTimeBy(3_000L)
        interactive.value = false
        runCurrent()
        bootMs += 60_000L
        advanceTimeBy(60_000L)
        runCurrent()
        assertFalse("Screen returned off before minInteractiveDelayMs; must stay asleep", resumed)
        // Turning screen back on after minInteractiveDelayMs wakes immediately.
        interactive.value = true
        runCurrent()
        assertTrue(resumed)
        job1.join()

        // Explicit wake signal still interrupts immediately before minInteractiveDelayMs.
        interactive.value = false
        resumed = false
        val job2 = launch {
            awaitDelayOrWake(
                timeoutMs = 10 * 60_000L,
                wake = wake,
                interactive = interactive,
                waitForInteractive = true,
                minInteractiveDelayMs = 60_000L,
                elapsedRealtimeMs = { bootMs },
            )
            resumed = true
        }
        runCurrent()
        wake.trySend(Unit)
        runCurrent()
        assertTrue(resumed)
        job2.join()

        // Deep CPU sleep advances boot time while coroutine uptime pauses -> screen-on catches up immediately.
        interactive.value = false
        resumed = false
        val job3 = launch {
            awaitDelayOrWake(
                timeoutMs = 10 * 60_000L,
                wake = wake,
                interactive = interactive,
                waitForInteractive = true,
                minInteractiveDelayMs = 60_000L,
                elapsedRealtimeMs = { bootMs },
            )
            resumed = true
        }
        runCurrent()
        bootMs += 2 * 60_000L
        interactive.value = true
        runCurrent()
        assertTrue("Screen-on after deep sleep exceeding minInteractiveDelayMs must wake immediately", resumed)
        job3.join()
    }

    @Test
    fun `presence policy suspends live stream on screen off only when sharePresence is off and no Drop transfer is active`() {
        // Unauthenticated or disconnected in background -> offline.
        assertFalse(
            PresencePolicy.shouldKeepLiveStream(
                authenticated = false,
                foreground = true,
                vpnState = VpnConnectionState.CONNECTED,
                interactive = true,
                sharePresence = true,
                hasOpenOrHeldDropTransfer = false,
            ),
        )
        assertFalse(
            PresencePolicy.shouldKeepLiveStream(
                authenticated = true,
                foreground = false,
                vpnState = VpnConnectionState.DISCONNECTED,
                interactive = true,
                sharePresence = true,
                hasOpenOrHeldDropTransfer = false,
            ),
        )
        // Screen off + sharePresence disabled -> suspend SSE.
        assertFalse(
            PresencePolicy.shouldKeepLiveStream(
                authenticated = true,
                foreground = false,
                vpnState = VpnConnectionState.CONNECTED,
                interactive = false,
                sharePresence = false,
                hasOpenOrHeldDropTransfer = false,
            ),
        )
        // Screen off + sharePresence enabled -> keep SSE live even on single-device accounts
        // (Family Help, Web Cabinet Remote Control, Sign-in Approval pushes, Account Notices).
        assertTrue(
            PresencePolicy.shouldKeepLiveStream(
                authenticated = true,
                foreground = false,
                vpnState = VpnConnectionState.CONNECTED,
                interactive = false,
                sharePresence = true,
                hasOpenOrHeldDropTransfer = false,
            ),
        )
        // Foreground or interactive always keeps SSE live even if sharePresence is off.
        assertTrue(
            PresencePolicy.shouldKeepLiveStream(
                authenticated = true,
                foreground = true,
                vpnState = VpnConnectionState.CONNECTED,
                interactive = false,
                sharePresence = false,
                hasOpenOrHeldDropTransfer = false,
            ),
        )
        assertTrue(
            PresencePolicy.shouldKeepLiveStream(
                authenticated = true,
                foreground = false,
                vpnState = VpnConnectionState.CONNECTED,
                interactive = true,
                sharePresence = false,
                hasOpenOrHeldDropTransfer = false,
            ),
        )
        // Active/held Drop transfer always keeps live stream open.
        assertTrue(
            PresencePolicy.shouldKeepLiveStream(
                authenticated = true,
                foreground = false,
                vpnState = VpnConnectionState.CONNECTED,
                interactive = false,
                sharePresence = false,
                hasOpenOrHeldDropTransfer = true,
            ),
        )
    }

    @Test
    fun `live load and maintenance back off in background while keeping foreground and full-node cadence`() {
        val now = 1_000_000L
        assertEquals(LiveLoadPolicy.CONNECTED_EVERY_MS, LiveLoadPolicy.connectedIntervalMs(foreground = true))
        assertEquals(LiveLoadPolicy.CONNECTED_BACKGROUND_EVERY_MS, LiveLoadPolicy.connectedIntervalMs(foreground = false))
        assertEquals(
            LiveLoadPolicy.CONNECTED_BACKGROUND_EVERY_MS,
            nextMaintenanceCheckDelayMs(
                nowMs = now,
                windows = emptyList(),
                connectedNodeId = node,
                legacyOverloadActive = true,
                currentNodeFull = false,
                interactive = true,
                foreground = false,
            ),
        )
        assertEquals(
            LiveLoadPolicy.FULL_RECHECK_MS,
            nextMaintenanceCheckDelayMs(
                nowMs = now,
                windows = emptyList(),
                connectedNodeId = node,
                legacyOverloadActive = true,
                currentNodeFull = true,
                interactive = true,
                foreground = false,
            ),
        )
    }

    @Test
    fun `config refresh and tsubasa revision sync back off during screen-off background and dedupe repeats`() {
        assertEquals(15 * 60_000L, configRefreshWaitMs(15 * 60_000L, interactive = true, foreground = false))
        assertEquals(15 * 60_000L, configRefreshWaitMs(15 * 60_000L, interactive = false, foreground = true))
        assertEquals(60 * 60_000L, configRefreshWaitMs(15 * 60_000L, interactive = false, foreground = false))

        // Screen-off background with Tsubasa inactive -> skip sync.
        assertTrue(
            shouldSkipTsubasaRevisionSync(
                announcedRevision = 12L,
                lastAttemptedRevision = 0L,
                elapsedSinceAttemptMs = 0L,
                interactive = false,
                foreground = false,
                tsubasaActive = false,
            ),
        )
        // Tsubasa active on screen-off -> allow sync for a fresh revision.
        assertFalse(
            shouldSkipTsubasaRevisionSync(
                announcedRevision = 12L,
                lastAttemptedRevision = 0L,
                elapsedSinceAttemptMs = 0L,
                interactive = false,
                foreground = false,
                tsubasaActive = true,
            ),
        )
        // Repeated non-advancing revision inside cooldown -> skip.
        assertTrue(
            shouldSkipTsubasaRevisionSync(
                announcedRevision = 12L,
                lastAttemptedRevision = 12L,
                elapsedSinceAttemptMs = 5 * 60_000L,
                interactive = true,
                foreground = true,
                tsubasaActive = true,
            ),
        )
        // Higher revision or elapsed past cooldown -> allow.
        assertFalse(
            shouldSkipTsubasaRevisionSync(
                announcedRevision = 13L,
                lastAttemptedRevision = 12L,
                elapsedSinceAttemptMs = 5 * 60_000L,
                interactive = true,
                foreground = true,
                tsubasaActive = true,
            ),
        )
        assertFalse(
            shouldSkipTsubasaRevisionSync(
                announcedRevision = 12L,
                lastAttemptedRevision = 12L,
                elapsedSinceAttemptMs = 15 * 60_000L,
                interactive = true,
                foreground = true,
                tsubasaActive = true,
            ),
        )
    }
}
