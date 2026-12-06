package com.leviknet.vpn.core.platform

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
}
