package com.leviknet.vpn.vpn

import android.net.ConnectivityManager
import com.leviknet.vpn.corehost.bindCoreSocket
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
    private class Fixture(
        scope: TestScope,
        radioFlow: Flow<String?>? = null,
        coldRadioWaitMs: Long = 0L,
        screenOffGraceMs: Long = 60_000L,
        rebindHoldMs: Long = 10_000L,
    ) {
        val consent = MutableStateFlow(false)
        val powerSave = MutableStateFlow(false)
        val deviceIdle = MutableStateFlow(false)
        val interactive = MutableStateFlow(true)
        val network = MutableStateFlow<String?>(null)
        val bindings = mutableListOf<String>()
        val updates = mutableListOf<String?>()
        var requested = 0
        var released = 0
        var rebinds = 0
        var failed = false
        var canRebind = true
        var holdRebind: CompletableDeferred<Boolean>? = null
        var canProtect = true
        val path = TurboRadioLease(
            scope = scope.backgroundScope,
            enabled = consent,
            requestRadio = { (radioFlow ?: network).onStart { requested++ }.onCompletion { released++ } },
            bindPrimary = { bindings.add("wifi") },
            bindRadio = { cell, _ -> bindings.add(cell); canProtect },
            updateUnderlying = { updates.add(it) },
            rebind = {
                rebinds++
                holdRebind?.await() ?: canRebind
            },
            onDisableFailed = { failed = true },
            powerSave = powerSave,
            deviceIdle = deviceIdle,
            interactive = interactive,
            coldRadioWaitMs = coldRadioWaitMs,
            screenOffGraceMs = screenOffGraceMs,
            rebindHoldMs = rebindHoldMs,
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
        // The rejected LTE bind never acquired a radio socket that would need moving on loss.
        assertEquals(2, f.rebinds)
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
        // An explicit in-flight rebind holds the cellular lease across stop/start for up to 10s.
        f.path.onRebindStarting()
        f.path.setActive(false)
        advanceTimeBy(9_000)
        f.path.setActive(true)
        advanceTimeBy(10_001)
        assertEquals(1, f.requested)
        assertEquals(0, f.released)
        assertEquals(0, f.rebinds)
        // Rebind stop that never restarts still releases after the 10s rebind hold window.
        f.path.onRebindStarting()
        f.path.setActive(false)
        advanceTimeBy(9_000)
        assertEquals(0, f.released)
        advanceTimeBy(1_001)
        assertEquals(1, f.released)
        assertEquals(0, f.rebinds)
    }

    @Test
    fun normalIdleStopReleasesCellularImmediatelyWithoutTailHold() = runTest {
        val f = Fixture(this)
        f.consent.value = true
        f.network.value = "lte"
        f.path.setActive(true)
        runCurrent()
        assertEquals(1, f.requested)
        assertEquals(0, f.released)
        // Normal idle/cooldown/failed stop (no rebind in flight) releases LTE in 0ms.
        f.path.setActive(false)
        runCurrent()
        assertEquals(1, f.released)
        assertEquals(listOf("lte", null), f.updates)
        assertEquals(0, f.rebinds)
    }

    @Test
    fun powerSaveAndDeviceIdleImmediatelyReleaseCellularAndGateBinderThreadsWithoutKillingVpn() = runTest {
        val f = Fixture(this)
        f.canRebind = false // Even if a primary rebind would fail, power gating must never call onDisableFailed.
        f.consent.value = true
        f.network.value = "lte"
        f.path.setActive(true)
        runCurrent()
        assertTrue(f.bind())
        assertTrue(f.path.boundToCellular)
        // Battery Saver immediately gates binder threads and releases cellular lease WITHOUT forcing primary rebind.
        f.powerSave.value = true
        assertFalse(f.path.boundToCellular)
        assertTrue(f.bind()) // Routes directly to primary Wi-Fi even before collector runs.
        runCurrent()
        assertEquals(1, f.released)
        assertEquals(0, f.rebinds)
        assertFalse(f.failed)
        assertEquals(listOf("lte", "wifi"), f.bindings)
        // Clearing Battery Saver re-acquires cellular while active.
        f.canRebind = true
        f.powerSave.value = false
        runCurrent()
        assertEquals(2, f.requested)
        assertTrue(f.bind())
        assertTrue(f.path.boundToCellular)
        // Entering Doze immediately releases cellular WITHOUT forcing primary rebind or terminal failure.
        f.canRebind = false
        f.deviceIdle.value = true
        assertFalse(f.path.boundToCellular)
        runCurrent()
        assertEquals(2, f.released)
        assertEquals(1, f.rebinds) // Only the recovery move back onto LTE when Battery Saver turned off.
        assertFalse(f.failed)
    }

    @Test
    fun screenOffBlocksNewCellularLeaseButAllowsBoundedGraceForActiveTransfer() = runTest {
        val f = Fixture(this, screenOffGraceMs = 60_000L)
        f.consent.value = true
        f.network.value = "lte"
        // Screen off BEFORE Turbo activates -> never spins up LTE for background Wi-Fi sync.
        f.interactive.value = false
        f.path.setActive(true)
        runCurrent()
        assertEquals(0, f.requested)
        assertTrue(f.bind())
        assertEquals(listOf("wifi"), f.bindings)
        // User wakes screen -> LTE is now acquired cleanly.
        f.interactive.value = true
        runCurrent()
        assertEquals(1, f.requested)
        assertTrue(f.bind())
        assertTrue(f.path.boundToCellular)
        // User turns screen off mid-download -> stays active during 60s grace, then releases.
        f.interactive.value = false
        advanceTimeBy(30_000)
        assertEquals(0, f.released)
        // Turning screen back on before grace expires cancels release.
        f.interactive.value = true
        advanceTimeBy(60_000)
        assertEquals(0, f.released)
        // Turning screen off for full 60s grace releases cellular cleanly WITHOUT forcing primary rebind or onDisableFailed.
        val rebindsBeforeGrace = f.rebinds
        f.canRebind = false
        f.interactive.value = false
        advanceTimeBy(60_001)
        assertEquals(1, f.released)
        assertEquals(rebindsBeforeGrace, f.rebinds)
        assertFalse(f.failed)
        assertFalse(f.path.boundToCellular)
    }

    @Test
    fun coldCellularWaitIgnoresInterimUnvalidatedNullAndBindsMobileDirectly() = runTest {
        val coldRadio = MutableSharedFlow<String?>(replay = 0, extraBufferCapacity = 2)
        val f = Fixture(this, radioFlow = coldRadio, coldRadioWaitMs = 500L)
        f.consent.value = true
        f.path.setActive(true)
        runCurrent()
        assertEquals(1, f.requested)

        val result = AtomicReference<TsubasaTransport?>(null)
        val done = CountDownLatch(1)
        val binderThread = Thread {
            result.set(f.path.bindTransport(FileDescriptor(), TsubasaTransport.WIFI))
            done.countDown()
        }
        binderThread.start()
        Thread.sleep(30)
        // Simulate Android firing onCapabilitiesChanged(VALIDATED=false) before VALIDATED=true.
        assertTrue(coldRadio.tryEmit(null))
        runCurrent()
        Thread.sleep(30)
        assertEquals("Interim unvalidated null must not abort the cold LTE wait prematurely", 1L, done.count)
        assertTrue(coldRadio.tryEmit("lte"))
        runCurrent()
        assertTrue("bindTransport should wake immediately when LTE arrives", done.await(2, TimeUnit.SECONDS))
        assertEquals(TsubasaTransport.MOBILE, result.get())
        assertEquals(listOf("lte"), f.bindings)
        assertEquals(0, f.rebinds)

        // Timeout fallback: when LTE never arrives, bindTransport falls back cleanly to primary Wi-Fi.
        val silentRadio = MutableSharedFlow<String?>(replay = 0, extraBufferCapacity = 1)
        val f2 = Fixture(this, radioFlow = silentRadio, coldRadioWaitMs = 80L)
        f2.consent.value = true
        f2.path.setActive(true)
        runCurrent()
        assertEquals(TsubasaTransport.WIFI, f2.path.bindTransport(FileDescriptor(), TsubasaTransport.WIFI))
        assertEquals(listOf("wifi"), f2.bindings)
        f.path.close()
        f2.path.close()
    }

    @Test
    fun dataSaverPreCheckAndAcquireTimeoutPolicy() {
        assertFalse(shouldRequestTurboCellular(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED))
        assertTrue(shouldRequestTurboCellular(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED))
        assertTrue(shouldRequestTurboCellular(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED))
        assertEquals(10_000, TURBO_CELLULAR_ACQUIRE_TIMEOUT_MS)
    }

    @Test
    fun primaryAndTransitReturnTheActualBoundTransportOrFailure() = runTest {
        val wifi = TsubasaTransport.physical(wifi = true, mobile = false, vpn = false)
        val mobile = TsubasaTransport.physical(wifi = false, mobile = true, vpn = false)
        val unknown = TsubasaTransport.physical(wifi = false, mobile = false, vpn = false)
        assertEquals(1, unknown.code)
        assertEquals(unknown, TsubasaTransport.physical(wifi = true, mobile = true, vpn = false))
        assertEquals(unknown, TsubasaTransport.physical(wifi = true, mobile = false, vpn = true))
        val fd = FileDescriptor()
        for (alternate in listOf(false, true)) {
            assertEquals(0, bindCoreSocket(fd, wifi, { false }, alternate, null))
            assertEquals(1, bindCoreSocket(fd, unknown, { true }, alternate, null))
            assertEquals(2, bindCoreSocket(fd, wifi, { true }, alternate, null))
            assertEquals(3, bindCoreSocket(fd, mobile, { true }, alternate, null))
        }
        val f = Fixture(this)
        f.consent.value = true
        f.network.value = "lte"
        f.path.setActive(true)
        runCurrent()
        // The network was ready before B opened. No rebind may cancel this first handshake.
        assertEquals(0, f.rebinds)
        assertEquals(2, bindCoreSocket(fd, wifi, { true }, false, f.path))
        assertEquals(3, bindCoreSocket(fd, wifi, { false }, true, f.path))
        assertEquals(listOf("lte"), f.bindings)
        f.canProtect = false
        assertEquals(0, bindCoreSocket(fd, wifi, { true }, true, f.path))
        f.consent.value = false
        assertEquals(2, bindCoreSocket(fd, wifi, { false }, true, f.path))
        runCurrent()
        assertEquals(1, f.rebinds)
        f.path.close()
        assertEquals(0, bindCoreSocket(fd, wifi, { true }, true, f.path))
    }

    @Test
    fun lateRebindFailureCannotTearDownAReplacementSession() = runTest {
        val f = Fixture(this)
        f.consent.value = true
        f.network.value = "lte"
        f.path.setActive(true)
        runCurrent()
        assertTrue(f.bind())
        val pending = CompletableDeferred<Boolean>()
        f.holdRebind = pending
        f.network.value = null
        runCurrent()
        assertEquals(1, f.rebinds)
        f.path.setActive(false)
        f.path.setActive(true)
        assertTrue(f.bind())
        pending.complete(false)
        runCurrent()
        assertFalse(f.failed)
        assertFalse(f.path.boundToCellular)
        assertEquals(listOf("lte", "wifi"), f.bindings)
    }

    @Test
    fun failedRebindCannotLeaveActiveCellularAfterOptOut() = runTest {
        val f = Fixture(this)
        f.network.value = "lte"
        f.consent.value = true
        f.path.setActive(true)
        runCurrent()
        assertTrue(f.bind())
        f.canRebind = false
        f.consent.value = false
        runCurrent()
        assertTrue(f.failed)
        assertEquals(1, f.released)
    }
}
