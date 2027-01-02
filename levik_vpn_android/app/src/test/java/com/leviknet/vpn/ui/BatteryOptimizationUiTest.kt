package com.leviknet.vpn.ui

import com.leviknet.vpn.vpn.VpnConnectionState
import com.leviknet.vpn.vpn.VpnSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BatteryOptimizationUiTest {
    @Test
    fun `withoutVolatileCounters strips 1s metrics so root AppUiState stays stable`() {
        val base = VpnSnapshot(
            state = VpnConnectionState.CONNECTED,
            serverId = "nl-1",
            serverName = "Netherlands",
            downloadedBytes = 100L,
            uploadedBytes = 50L,
            downloadBytesPerSecond = 1_000L,
            uploadBytesPerSecond = 500L,
            connectedDurationSeconds = 12L,
            pausedRemainingSeconds = 0L,
        )
        val nextSecond = base.copy(
            downloadedBytes = 2_048L,
            uploadedBytes = 1_024L,
            downloadBytesPerSecond = 1_948L,
            uploadBytesPerSecond = 974L,
            connectedDurationSeconds = 13L,
        )
        assertTrue(onlyVolatileVpnCountersChanged(base, nextSecond))
        assertEquals(base.withoutVolatileCounters(), nextSecond.withoutVolatileCounters())
        assertEquals(0L, nextSecond.withoutVolatileCounters().downloadedBytes)
        assertEquals(0L, nextSecond.withoutVolatileCounters().connectedDurationSeconds)

        val serverSwitched = nextSecond.copy(serverId = "de-1")
        assertFalse(onlyVolatileVpnCountersChanged(base, serverSwitched))
    }

    @Test
    fun `connection dial paces idle frames and keeps full cadence when moving or responding`() {
        assertEquals(
            CONNECTION_DIAL_IDLE_FRAME_DELAY_MS,
            connectionDialFrameDelayMs(moving = false, responding = false, energyDelta = 0f),
        )
        assertTrue(CONNECTION_DIAL_IDLE_FRAME_DELAY_MS in 50L..66L)
        assertEquals(0L, connectionDialFrameDelayMs(moving = true, responding = false, energyDelta = 0f))
        assertEquals(0L, connectionDialFrameDelayMs(moving = false, responding = true, energyDelta = 0f))
        assertEquals(0L, connectionDialFrameDelayMs(moving = false, responding = false, energyDelta = 0.2f))
    }

    @Test
    fun `foreground poll turn pauses while backgrounded and wakes immediately on foreground`() = runTest {
        val foreground = MutableStateFlow(true)
        var polls = 0
        val job = launch {
            while (true) {
                awaitForegroundPollTurn(intervalMs = 3_000L, appInForeground = foreground)
                polls++
            }
        }

        // Foreground polling ticks every 3s.
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(1, polls)

        // Backgrounding cancels the pending delay and suppresses all polls indefinitely.
        advanceTimeBy(1_000L)
        runCurrent()
        foreground.value = false
        runCurrent()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(1, polls)

        // Returning to foreground resumes immediately without waiting 3s again.
        foreground.value = true
        runCurrent()
        assertEquals(2, polls)

        // Normal 3s foreground cadence continues afterwards.
        advanceTimeBy(2_999L)
        runCurrent()
        assertEquals(2, polls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(3, polls)

        job.cancel()
    }

    @Test
    fun `server ping cache uses 60s success TTL`() {
        assertEquals(60_000L, ServerPingCache.SUCCESS_TTL_MS)
    }
}
