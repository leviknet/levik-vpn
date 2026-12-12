package com.leviknet.vpn.ui

import androidx.compose.ui.unit.dp
import com.leviknet.vpn.data.ThemeMode
import com.leviknet.vpn.ui.theme.levikLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LevikLayoutTest {
    @Test fun previousThemesKeepTheirAppearance() {
        assertEquals(ThemeMode.DARK, ThemeMode.fromStored("AMOLED"))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStored(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStored("future"))
        ThemeMode.entries.forEach { assertEquals(it, ThemeMode.fromStored(it.name)) }
    }

    @Test fun dialGivesUpSpaceToLargeTextAndStaysInsideWindow() {
        for (width in listOf(280, 320, 360, 412, 480, 600, 840)) {
            for (height in listOf(250, 480, 600, 740, 1024)) {
                val normal = levikLayout(width.dp, height.dp, 1f)
                for (scale in listOf(1f, 1.15f, 1.3f, 1.5f, 2f)) {
                    val layout = levikLayout(width.dp, height.dp, scale)
                    assertTrue(layout.dialHeight in 172.dp..minOf(width.dp, 280.dp))
                    assertTrue(layout.dialHeight <= normal.dialHeight)
                    assertTrue(layout.gap <= normal.gap)
                }
            }
        }
    }
}
