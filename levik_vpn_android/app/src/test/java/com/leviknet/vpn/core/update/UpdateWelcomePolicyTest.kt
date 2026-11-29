package com.leviknet.vpn.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateWelcomePolicyTest {
    @Test
    fun `shows news after upgrades once per installed version`() {
        assertFalse(shouldShowUpgrade(123, 0, false))
        assertTrue(shouldShowUpgrade(123, 0, true))
        assertTrue(shouldShowUpgrade(123, 122, false))
        assertFalse(shouldShowUpgrade(123, 123, true))
        assertFalse(shouldShowUpgrade(123, 124, true))
    }

    @Test
    fun `notes prefer the app language and fall back to the other translation`() {
        assertEquals("Русский", InstalledReleaseNotes("Русский", "English").localized("ru"))
        assertEquals("English", InstalledReleaseNotes("Русский", "English").localized("uk"))
        assertEquals("English", InstalledReleaseNotes(null, "English").localized("ru"))
    }
}
