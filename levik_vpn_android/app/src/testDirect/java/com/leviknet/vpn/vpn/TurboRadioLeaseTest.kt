package com.leviknet.vpn.vpn

import java.io.FileDescriptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TurboRadioLeaseTest {
    private class Fixture(scope: TestScope) {
        val consent = MutableStateFlow(false)
        val network = MutableStateFlow<String?>(null)
        val bindings = mutableListOf<String>()
        val updates = mutableListOf<String?>()
        var requested = 0
        var released = 0
        var rebinds = 0
        var failed = false
        var canRebind = true
        var canProtect = true
        val path = TurboRadioLease(
            scope = scope.backgroundScope,
            enabled = consent,
            requestRadio = { network.onStart { requested++ }.onCompletion { released++ } },
            bindPrimary = { bindings.add("wifi") },
            bindRadio = { cell, _ -> bindings.add(cell); canProtect },
            updateUnderlying = { updates.add(it) },
            rebind = { rebinds++; canRebind },
            onDisableFailed = { failed = true },
        )
        fun bind() = path.bind(FileDescriptor())
    }

    @Test
    fun onlyConsentedActiveTurboRequestsCellularAndOptOutReleasesItImmediately() = runTest {
        val f = Fixture(this)
        f.network.value = "lte"
        f.path.setActive(true)
        runCurrent()
        assertTrue(f.bind())
        assertEquals(0, f.requested)
        f.consent.value = true
        runCurrent()
        assertEquals(1, f.requested)
        assertFalse(f.path.boundToCellular)
        assertTrue(f.bind())
        assertTrue(f.path.boundToCellular)
        f.consent.value = false
        assertFalse(f.path.boundToCellular)
        assertTrue(f.bind()) // Even before the collector runs the binder callback sees opt-out.
        runCurrent()
        assertEquals(1, f.released)
        assertEquals(listOf("wifi", "lte", "wifi"), f.bindings)
        assertEquals(listOf("lte", null), f.updates)
        assertEquals(2, f.rebinds)
        assertFalse(f.failed)
    }

    @Test
    fun disappearanceAndReturnRebindWithoutFallingThroughToUnprotectedSockets() = runTest {
        val f = Fixture(this)
        f.consent.value = true
        runCurrent()
        assertEquals(0, f.requested)
        f.path.setActive(true)
        runCurrent()
        assertTrue(f.bind())
        f.network.value = "lte"
        runCurrent()
        f.canProtect = false
        assertFalse(f.bind())
        assertFalse(f.path.boundToCellular)
        f.network.value = null
        runCurrent()
        assertTrue(f.bind())
        f.network.value = "5g"
        f.canProtect = true
        runCurrent()
        assertTrue(f.bind())
        assertEquals(listOf("wifi", "lte", "wifi", "5g"), f.bindings)
        assertEquals(3, f.rebinds)
        f.path.close()
        f.path.close()
        runCurrent()
        assertFalse(f.bind())
        assertEquals(1, f.released)
        assertEquals(listOf("lte", null, "5g", null), f.updates)
    }

    @Test
    fun nativeReconfigurationDoesNotCauseRadioRequestLoop() = runTest {
        val f = Fixture(this)
        f.consent.value = true
        f.network.value = "lte"
        f.path.setActive(true)
        runCurrent()
        f.path.setActive(false)
        advanceTimeBy(9_000)
        f.path.setActive(true)
        advanceTimeBy(10_001)
        assertEquals(1, f.requested)
        assertEquals(0, f.released)
        assertEquals(1, f.rebinds)
        f.path.setActive(false)
        advanceTimeBy(10_001)
        assertEquals(1, f.released)
        assertEquals(1, f.rebinds)
    }

    @Test
    fun failedRebindCannotLeaveActiveCellularAfterOptOut() = runTest {
        val f = Fixture(this)
        f.network.value = "lte"
        f.consent.value = true
        f.path.setActive(true)
        runCurrent()
        f.canRebind = false
        f.consent.value = false
        runCurrent()
        assertTrue(f.failed)
        assertEquals(1, f.released)
    }
}
