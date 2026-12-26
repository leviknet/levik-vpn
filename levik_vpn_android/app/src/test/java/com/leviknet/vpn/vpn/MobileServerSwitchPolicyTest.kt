package com.leviknet.vpn.vpn

import com.leviknet.vpn.core.network.WhitelistMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileServerSwitchPolicyTest {
    @Test
    fun `validated wifi returns auto mobile session even while cellular is retained`() {
        assertTrue(shouldReturnFromMobileServer(true, false, true, true, false))
        assertTrue(shouldReturnFromMobileServer(true, false, true, false, true))
    }

    @Test
    fun `captive wifi and cellular do not cause premature mobile handover`() {
        assertEquals(false, shouldReturnFromMobileServer(true, false, false, true, true))
        assertEquals(false, shouldReturnFromMobileServer(true, true, true, true, true))
    }

    @Test
    fun `wifi handover preserves manual relay and ordinary server choices`() {
        assertEquals(false, shouldReturnFromMobileServer(true, false, true, false, false))
        assertEquals(false, shouldReturnFromMobileServer(false, false, true, true, true))
    }

    @Test
    fun `confirmed cellular restriction does not require a third probe`() {
        val policy = MobileServerSwitchPolicy(requiredConfirmations = 2, cooldownMs = 0)

        assertEquals(
            MobileServerSwitchDecision.TO_MOBILE,
            policy.evaluate(true, false, true, WhitelistMode.ACTIVE, "cell", 1),
        )
    }

    @Test
    fun `does not enter mobile mode from wifi or unknown probes`() {
        val policy = MobileServerSwitchPolicy(requiredConfirmations = 1, cooldownMs = 0)

        assertEquals(
            MobileServerSwitchDecision.NONE,
            policy.evaluate(true, false, false, WhitelistMode.ACTIVE, "wifi", 1),
        )
        assertEquals(
            MobileServerSwitchDecision.NONE,
            policy.evaluate(true, false, true, WhitelistMode.UNKNOWN, "cell", 2),
        )
    }

    @Test
    fun `a pending return waits out cooldown and an unknown round resets its evidence`() {
        val policy = MobileServerSwitchPolicy()
        assertEquals(MobileServerSwitchDecision.TO_MOBILE,
            policy.evaluate(true, false, true, WhitelistMode.ACTIVE, "cell", 1000))
        assertEquals(MobileServerSwitchDecision.NONE,
            policy.evaluate(true, true, true, WhitelistMode.INACTIVE, "cell", 9000))
        assertEquals(82_000L, policy.confirmationDelayMs(9000, 6000))
        policy.evaluate(true, true, true, WhitelistMode.UNKNOWN, "cell", 91000)
        assertTrue(!policy.hasPendingCandidate())
        assertEquals(MobileServerSwitchDecision.NONE,
            policy.evaluate(true, true, true, WhitelistMode.INACTIVE, "cell", 92000))
        assertEquals(6_000L, policy.confirmationDelayMs(92000, 6000))
    }

    @Test
    fun `returns from mobile mode after two unrestricted confirmations`() {
        val policy = MobileServerSwitchPolicy(requiredConfirmations = 2, cooldownMs = 0)

        assertEquals(
            MobileServerSwitchDecision.NONE,
            policy.evaluate(true, true, true, WhitelistMode.INACTIVE, "cell", 1),
        )
        assertEquals(
            MobileServerSwitchDecision.TO_REGULAR,
            policy.evaluate(true, true, true, WhitelistMode.INACTIVE, "cell", 2),
        )
    }

    @Test
    fun `a server chosen by hand also leaves for a mobile one under allowlists`() {
        val policy = MobileServerSwitchPolicy(requiredConfirmations = 1, cooldownMs = 0)

        assertEquals(
            MobileServerSwitchDecision.TO_MOBILE,
            policy.evaluate(false, false, true, WhitelistMode.ACTIVE, "cell", 1),
        )
        assertTrue(!policy.hasPendingCandidate())
    }

    @Test
    fun `by hand the way back leads only where the app moved away from`() {
        val policy = MobileServerSwitchPolicy(requiredConfirmations = 1, cooldownMs = 0)

        // A mobile server the user picked stays.
        assertEquals(
            MobileServerSwitchDecision.NONE,
            policy.evaluate(false, true, true, WhitelistMode.INACTIVE, "cell", 1),
        )
        assertEquals(
            MobileServerSwitchDecision.TO_REGULAR,
            policy.evaluate(false, true, true, WhitelistMode.INACTIVE, "cell", 2, returnPending = true),
        )
    }

    @Test
    fun `a regular server the user picked under allowlists is kept`() {
        val policy = MobileServerSwitchPolicy(requiredConfirmations = 2, cooldownMs = 0)

        assertEquals(
            MobileServerSwitchDecision.NONE,
            policy.evaluate(false, false, true, WhitelistMode.ACTIVE, "cell", 1, userOverride = true),
        )
        assertTrue(!policy.hasPendingCandidate())
        assertEquals(MobileServerSwitchDecision.TO_MOBILE,
            policy.evaluate(true, false, true, WhitelistMode.ACTIVE, "cell", 2))
        assertTrue(!policy.hasPendingCandidate())
    }
}
