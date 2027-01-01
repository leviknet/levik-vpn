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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch

/** Lifetime is exactly one Tsubasa engine session. Never used for A, DNS, probes or other engines. */
interface TsubasaSecondaryPath : AutoCloseable {
    val boundToCellular: Boolean get() = false
    fun setActive(active: Boolean)
    fun bind(fd: FileDescriptor): Boolean
}

/**
 * A request exists only while the user consents and a Turbo transit is in use.
 * Briefly retain the radio across the stop/start pair caused by a native rebind.
 * Disabling the setting bypasses that delay and also gates binder threads immediately.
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
) : TsubasaSecondaryPath {
    private val active = MutableStateFlow(false)
    private val selected = AtomicReference<N?>(null)
    private val bound = AtomicReference<N?>(null)
    override val boundToCellular: Boolean
        get() = active.value && enabled.value && !closed.get() && bound.get()?.let { it == selected.get() } == true
    private val closed = AtomicBoolean(false)
    private val observer = scope.launch {
        val demand = active.mapLatest { running ->
            if (!running) delay(10_000)
            running
        }
        combine(enabled, demand) { consent, needed -> consent && needed }
            .distinctUntilChanged()
            .flatMapLatest { acquire -> if (acquire) requestRadio() else flowOf(null) }
            .distinctUntilChanged()
            .collect { network ->
                if (closed.get()) return@collect
                val next = network.takeIf { enabled.value }
                val old = selected.getAndSet(next)
                if (old == next) return@collect
                bound.set(null)
                updateUnderlying(next)
                if (active.value && !rebind() && old != null && !closed.get()) {
                    // A stale cellular path must not continue after an opt-out or policy change.
                    onDisableFailed()
                }
            }
    }

    override fun setActive(active: Boolean) {
        if (!active) bound.set(null)
        if (!closed.get()) this.active.value = active
    }

    override fun bind(fd: FileDescriptor): Boolean {
        if (closed.get()) return false
        val network = selected.get()
        return if (network != null && enabled.value) {
            // If protection or binding fails, discard this descriptor; never allow an unbound dial.
            val success = bindRadio(network, fd) && enabled.value && selected.get() == network && !closed.get()
            if (success) bound.set(network)
            success
        } else {
            bindPrimary(fd) && !closed.get()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        observer.cancel()
        if (selected.getAndSet(null) != null) updateUnderlying(null)
    }
}

@RequiresApi(Build.VERSION_CODES.P)
internal fun turboCellularNetwork(context: Context, wifi: Network): Flow<Network?> = callbackFlow {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()
    val network = AtomicReference<Network?>(null)
    val blocked = AtomicReference<Network?>(null)
    fun publish(candidate: Network?, caps: NetworkCapabilities?) {
        val allowed = candidate != null && candidate != wifi && candidate != blocked.get() &&
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) &&
            cm.restrictBackgroundStatus != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        trySend(candidate.takeIf { allowed })
    }
    fun refresh() {
        val candidate = network.get()
        publish(candidate, candidate?.let(cm::getNetworkCapabilities))
    }
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) {
            network.set(n)
            publish(n, caps)
        }

        override fun onBlockedStatusChanged(n: Network, isBlocked: Boolean) {
            if (isBlocked) blocked.set(n) else if (blocked.get() == n) blocked.set(null)
            if (network.get() == n) refresh()
        }

        override fun onLost(n: Network) {
            if (network.get() == n) {
                network.set(null)
                trySend(null)
            }
        }

        override fun onUnavailable() {
            network.set(null)
            trySend(null)
            close()
        }
    }
    val saver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }
    var registered = false
    var requested = false
    try {
        ContextCompat.registerReceiver(
            context, saver, IntentFilter(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registered = true
        cm.requestNetwork(request, callback)
        requested = true
    } catch (_: RuntimeException) {
        // Vendor restrictions or exhausted callback budget. Continue over the original network.
        trySend(null)
        close()
    }
    awaitClose {
        if (requested) runCatching { cm.unregisterNetworkCallback(callback) }
        if (registered) runCatching { context.unregisterReceiver(saver) }
    }
}
