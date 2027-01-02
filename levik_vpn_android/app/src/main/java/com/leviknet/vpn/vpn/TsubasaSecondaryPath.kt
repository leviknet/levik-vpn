package com.leviknet.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.FileDescriptor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

/** JNI classification of a successful bind. Zero is reserved for protection/binding failure. */
enum class TsubasaTransport(val code: Int) {
    OTHER(1), WIFI(2), MOBILE(3);

    companion object {
        internal fun physical(wifi: Boolean, mobile: Boolean, vpn: Boolean): TsubasaTransport = when {
            vpn || wifi == mobile -> OTHER
            wifi -> WIFI
            else -> MOBILE
        }
    }
}

/** Lifetime is exactly one Tsubasa engine session. Never used for A, DNS, probes or other engines. */
interface TsubasaSecondaryPath : AutoCloseable {
    val boundToCellular: Boolean get() = false
    val isTurboActive: Boolean get() = false
    fun setActive(active: Boolean)
    fun onRebindStarting() = Unit
    fun bind(fd: FileDescriptor): Boolean
    fun bindTransport(fd: FileDescriptor, primary: TsubasaTransport): TsubasaTransport? =
        TsubasaTransport.OTHER.takeIf { bind(fd) }
}

/**
 * A request exists only while the user consents, power policy permits, and a Turbo transit is in use.
 * Retains the radio across the stop/start pair caused by an in-flight native rebind, while releasing
 * immediately (0ms) on normal idle/cooldown/failed exits.
 * Disabling consent, Battery Saver, or Doze releases the lease and gates binder threads immediately.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TurboRadioLease<N : Any>(
    scope: CoroutineScope,
    private val enabled: StateFlow<Boolean>,
    private val requestRadio: () -> Flow<N?>,
    private val bindPrimary: (FileDescriptor) -> Boolean,
    private val bindRadio: (N, FileDescriptor) -> Boolean,
    private val updateUnderlying: (N?) -> Unit,
    private val rebind: suspend () -> Boolean,
    private val onDisableFailed: () -> Unit,
    private val powerSave: StateFlow<Boolean> = MutableStateFlow(false),
    private val deviceIdle: StateFlow<Boolean> = MutableStateFlow(false),
    private val interactive: StateFlow<Boolean> = MutableStateFlow(true),
    private val coldRadioWaitMs: Long = COLD_RADIO_WAIT_MS,
    private val screenOffGraceMs: Long = SCREEN_OFF_GRACE_MS,
    private val rebindHoldMs: Long = REBIND_HOLD_MS,
) : TsubasaSecondaryPath {
    private data class AcquireInputs(
        val consent: Boolean,
        val needed: Boolean,
        val saver: Boolean,
        val doze: Boolean,
        val screenOn: Boolean,
    )

    private val active = MutableStateFlow(false)
    // Serialize the short local bind with lease changes. A binder result and its transport
    // must describe the same socket, even when connectivity callbacks race the native dial.
    private val lock = ReentrantLock()
    private val radioSignal = lock.newCondition()
    private var selected: N? = null
    private var boundRadio: N? = null
    private var boundPrimary = false
    private var closed = false
    private var epoch = 0L
    private var holdAcrossRebind = false
    private var releasedForPower = false
    private var radioRequested = false
    private var radioPending = false

    private fun cellularAllowedNow(): Boolean =
        enabled.value && !powerSave.value && !deviceIdle.value

    override val boundToCellular: Boolean
        get() = lock.withLock {
            active.value && cellularAllowedNow() && !closed && boundRadio != null && boundRadio == selected
        }

    override val isTurboActive: Boolean
        get() = lock.withLock { !closed && active.value }

    private val observer = scope.launch {
        val demand = active.mapLatest { running ->
            if (!running) {
                val hold = lock.withLock { holdAcrossRebind }
                if (hold && rebindHoldMs > 0L) {
                    delay(rebindHoldMs)
                }
                lock.withLock { holdAcrossRebind = false }
            } else {
                lock.withLock { holdAcrossRebind = false }
            }
            running
        }
        var leaseHeld = false
        combine(enabled, demand, powerSave, deviceIdle, interactive) { consent, needed, saver, doze, screenOn ->
            AcquireInputs(consent, needed, saver, doze, screenOn)
        }
            .transformLatest { input ->
                val allowed = input.consent && input.needed && !input.saver && !input.doze
                if (!allowed) {
                    val powerBlocked = input.consent && input.needed && (input.saver || input.doze)
                    leaseHeld = false
                    lock.withLock {
                        releasedForPower = powerBlocked
                        radioPending = false
                        radioSignal.signalAll()
                    }
                    emit(false)
                } else if (input.screenOn) {
                    leaseHeld = true
                    lock.withLock { releasedForPower = false }
                    emit(true)
                } else if (leaseHeld) {
                    // Already holding LTE when screen turned off: allow a bounded grace window.
                    lock.withLock { releasedForPower = false }
                    emit(true)
                    if (screenOffGraceMs > 0L) delay(screenOffGraceMs)
                    leaseHeld = false
                    lock.withLock {
                        releasedForPower = true
                        radioPending = false
                        radioSignal.signalAll()
                    }
                    emit(false)
                } else {
                    // Never acquire a NEW cellular lease while screen is off (background Wi-Fi syncs).
                    lock.withLock {
                        releasedForPower = true
                        radioPending = false
                        radioSignal.signalAll()
                    }
                    emit(false)
                }
            }
            .distinctUntilChanged()
            .flatMapLatest { acquire ->
                if (acquire) {
                    requestRadio()
                        .onStart {
                            lock.withLock {
                                radioRequested = true
                                if (!closed && selected == null) radioPending = true
                            }
                        }
                        .onCompletion {
                            lock.withLock {
                                radioRequested = false
                                radioPending = false
                                radioSignal.signalAll()
                            }
                        }
                } else {
                    lock.withLock {
                        radioRequested = false
                        radioPending = false
                        radioSignal.signalAll()
                    }
                    flowOf(null)
                }
            }
            .conflate()
            .collect { network ->
                val generation = lock.withLock {
                    if (closed) return@collect
                    val next = network.takeIf { cellularAllowedNow() }
                    if (next != null) {
                        radioPending = false
                        releasedForPower = false
                    }
                    // Do NOT clear radioPending on an interim unvalidated null emitted while
                    // radioRequested is still active; cold LTE bring-up fires unvalidated
                    // onCapabilitiesChanged before VALIDATED arrives.
                    if (next == selected) {
                        if (next != null) radioSignal.signalAll()
                        return@collect
                    }
                    selected = next
                    if (next != null) radioSignal.signalAll()
                    updateUnderlying(next)
                    // When releasing LTE for Battery Saver, Doze, or screen-off grace while user
                    // consent remains enabled, never force a primary-session rebind or terminal
                    // failure: Go's SetPowerMode tears down B cleanly without disrupting Wi-Fi A.
                    if (next == null && enabled.value && (releasedForPower || powerSave.value || deviceIdle.value)) {
                        return@collect
                    }
                    // Radio readiness can precede the very first B socket. Rebinding then
                    // would cancel the handshake that is about to use this very network.
                    val needsMove = (boundRadio != null && boundRadio != next) || (boundPrimary && next != null)
                    if (!active.value || !needsMove) return@collect
                    // Only hold the cellular lease across the stop/start pair when moving onto a non-null radio.
                    if (next != null) holdAcrossRebind = true
                    epoch
                }
                // Do not hold the bind lock across IPC: rebind can itself call setActive or bind.
                val rebound = rebind()
                if (!rebound) {
                    val consentRevokedWithStaleRadio = lock.withLock {
                        holdAcrossRebind = false
                        !closed && !enabled.value && active.value && epoch == generation &&
                            boundRadio != null && boundRadio != selected
                    }
                    if (consentRevokedWithStaleRadio) onDisableFailed()
                }
            }
    }

    override fun onRebindStarting() {
        lock.withLock {
            if (!closed && active.value && selected != null && cellularAllowedNow()) {
                holdAcrossRebind = true
            }
        }
    }

    override fun setActive(active: Boolean) {
        lock.withLock {
            if (closed) return
            if (!active) {
                epoch++
                boundRadio = null
                boundPrimary = false
                radioPending = false
            } else if (!radioRequested && selected == null && cellularAllowedNow() && interactive.value) {
                // Signal a pending cold LTE bring-up before the first alternate bind races observer startup.
                radioPending = true
            }
            this.active.value = active
            radioSignal.signalAll()
        }
    }

    override fun bind(fd: FileDescriptor): Boolean = bindTransport(fd, TsubasaTransport.OTHER) != null

    override fun bindTransport(fd: FileDescriptor, primary: TsubasaTransport): TsubasaTransport? = lock.withLock {
        if (closed) return null
        if (selected == null && active.value && cellularAllowedNow() && radioPending && coldRadioWaitMs > 0L) {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(coldRadioWaitMs)
            while (!closed && selected == null && active.value && cellularAllowedNow() && radioPending) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) {
                    radioPending = false
                    break
                }
                val sliceNs = minOf(remainingNs, TimeUnit.MILLISECONDS.toNanos(COLD_WAIT_POLL_SLICE_MS))
                try {
                    radioSignal.awaitNanos(sliceNs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (closed) return null
        }
        val network = selected
        if (network != null && cellularAllowedNow() && active.value) {
            // A failed bind must discard the descriptor, never fall back to an unprotected dial.
            if (!bindRadio(network, fd) || !cellularAllowedNow()) return null
            boundRadio = network
            holdAcrossRebind = false
            TsubasaTransport.MOBILE
        } else {
            if (!bindPrimary(fd)) return null
            boundPrimary = true
            primary
        }
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            holdAcrossRebind = false
            releasedForPower = false
            radioRequested = false
            radioPending = false
            radioSignal.signalAll()
            observer.cancel()
            if (selected != null) updateUnderlying(null)
            selected = null
            boundRadio = null
        }
    }

    companion object {
        const val COLD_RADIO_WAIT_MS = 1_500L
        const val SCREEN_OFF_GRACE_MS = 60_000L
        const val REBIND_HOLD_MS = 10_000L
        private const val COLD_WAIT_POLL_SLICE_MS = 100L
    }
}

internal const val TURBO_CELLULAR_ACQUIRE_TIMEOUT_MS = 10_000

internal fun shouldRequestTurboCellular(restrictBackgroundStatus: Int): Boolean =
    restrictBackgroundStatus != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED

@RequiresApi(Build.VERSION_CODES.P)
internal fun buildTurboCellularNetworkRequest(): NetworkRequest =
    NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
        .build()

@RequiresApi(Build.VERSION_CODES.P)
internal fun turboCellularNetwork(context: Context, wifi: Network): Flow<Network?> = callbackFlow {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    if (cm == null) {
        trySend(null)
        close()
        return@callbackFlow
    }
    val request = buildTurboCellularNetworkRequest()
    val stateLock = Any()
    val network = AtomicReference<Network?>(null)
    val published = AtomicReference<Network?>(null)
    val blocked = AtomicReference<Network?>(null)
    var activeCallback: ConnectivityManager.NetworkCallback? = null
    var registered = false

    fun publish(candidate: Network?, caps: NetworkCapabilities?) {
        val allowed = candidate != null && candidate != wifi && candidate != blocked.get() &&
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) &&
            shouldRequestTurboCellular(cm.restrictBackgroundStatus)
        val next = candidate.takeIf { allowed }
        // Do not emit an interim null while waiting for initial validation on a cold LTE bearer;
        // only emit null when revoking a previously published network (or via stopRequest/onUnavailable).
        if (next == null && published.get() == null) return
        if (published.getAndSet(next) != next) {
            trySend(next)
        }
    }

    fun refresh() {
        val candidate = network.get()
        publish(candidate, candidate?.let(cm::getNetworkCapabilities))
    }

    fun stopRequest() {
        val callback = synchronized(stateLock) {
            activeCallback.also { activeCallback = null }
        } ?: return
        network.set(null)
        published.set(null)
        blocked.set(null)
        runCatching { cm.unregisterNetworkCallback(callback) }
        trySend(null)
    }

    fun startRequestIfAllowed() {
        if (!shouldRequestTurboCellular(cm.restrictBackgroundStatus)) {
            stopRequest()
            published.set(null)
            trySend(null)
            return
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
                if (synchronized(stateLock) { activeCallback !== this }) return
                network.set(n)
                publish(n, caps)
            }

            override fun onBlockedStatusChanged(n: Network, isBlocked: Boolean) {
                if (synchronized(stateLock) { activeCallback !== this }) return
                if (isBlocked) blocked.set(n) else if (blocked.get() == n) blocked.set(null)
                if (network.get() == n) refresh()
            }

            override fun onLost(n: Network) {
                if (synchronized(stateLock) { activeCallback !== this }) return
                if (network.get() == n) {
                    network.set(null)
                    if (published.getAndSet(null) != null) {
                        trySend(null)
                    }
                }
            }

            override fun onUnavailable() {
                synchronized(stateLock) {
                    if (activeCallback !== this) return
                    activeCallback = null
                }
                network.set(null)
                published.set(null)
                blocked.set(null)
                trySend(null)
                close()
            }
        }
        synchronized(stateLock) {
            if (activeCallback != null) return
            activeCallback = callback
        }
        try {
            cm.requestNetwork(request, callback, TURBO_CELLULAR_ACQUIRE_TIMEOUT_MS)
        } catch (_: RuntimeException) {
            synchronized(stateLock) {
                if (activeCallback === callback) activeCallback = null
            }
            // Vendor restrictions or exhausted callback budget. Continue over the original network.
            trySend(null)
            close()
        }
    }

    val saver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (shouldRequestTurboCellular(cm.restrictBackgroundStatus)) {
                startRequestIfAllowed()
                refresh()
            } else {
                stopRequest()
            }
        }
    }
    try {
        ContextCompat.registerReceiver(
            context, saver, IntentFilter(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registered = true
        startRequestIfAllowed()
    } catch (_: RuntimeException) {
        trySend(null)
        close()
    }
    awaitClose {
        stopRequest()
        if (registered) runCatching { context.unregisterReceiver(saver) }
    }
}
