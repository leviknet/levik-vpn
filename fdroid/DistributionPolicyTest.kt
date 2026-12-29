package com.leviknet.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DistributionPolicyTest {
    @Test
    fun `repository manages updates independently of Play and Direct`() {
        assertEquals("fdroid", BuildConfig.FLAVOR)
        assertFalse(BuildConfig.IS_PLAY_DISTRIBUTION)
        assertFalse(BuildConfig.SELF_UPDATE_ENABLED)
        assertFalse(BuildConfig.PLAY_INTEGRITY_ENABLED)
        assertTrue(BuildConfig.EXTERNAL_PURCHASES_ENABLED)
        assertTrue(BuildConfig.LEVIK_RELAY_ENABLED)
    }
}
