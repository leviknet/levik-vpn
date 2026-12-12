package com.leviknet.vpn.ui

import com.leviknet.vpn.data.DailyTraffic
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficChartsTest {
    @Test
    fun `week contains calendar days and keeps missing dates empty across New Year`() {
        val history = listOf(
            DailyTraffic("2025-12-27", 900, 20),
            DailyTraffic("2025-12-28", 32, 4),
            DailyTraffic("2026-01-03", 18, 8),
            DailyTraffic("2026-01-04", 100, 8),
        )
        val week = trafficWindow(history, 7, LocalDate.of(2026, 1, 3))
        assertEquals(7, week.size)
        assertEquals(history[1], week.first())
        assertEquals(DailyTraffic("2026-01-01"), week[4])
        assertEquals(history[2], week.last())
        assertEquals(50L, week.sumOf { it.downloadedBytes })
        assertEquals(12L, week.sumOf { it.uploadedBytes })
    }

    @Test
    fun `month covers 30 days ending today even without history`() {
        val month = trafficWindow(emptyList(), 30, LocalDate.of(2024, 3, 1))
        assertEquals(30, month.size)
        assertEquals(DailyTraffic("2024-02-01"), month.first())
        assertEquals(DailyTraffic("2024-02-29"), month[28])
        assertEquals(DailyTraffic("2024-03-01"), month.last())
    }

    @Test
    fun `speed samples exclude older sessions stale values and duplicate current readings`() {
        val current = SpeedSample(1200, 480, 100_000)
        val before = SpeedSample(42, 0, 39_999)
        val minute = SpeedSample(16, 5, 40_000)
        val recent = SpeedSample(4, 2, 98_200)
        val history = listOf(before, minute, recent, current, SpeedSample(0, 0, 101_000))
        assertEquals(listOf(minute, recent, current), speedWindow(history, 500, current))
        assertEquals(listOf(recent, current), speedWindow(history, 2, current))
        assertEquals(listOf(current), speedWindow(history, 0, current))
    }
}
