package com.leviknet.vpn.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

class NetworkMonitor(
    context: Context,
    private val handleAvailable: (Network) -> Unit,
    private val handleLost: (Network) -> Unit,
) {
    private val connectivityManager =
        context.getSystemService(ConnectivityManager::class.java)
    private val cellularRequestLock = Any()
    private var started = false
    private val knownCapabilities = java.util.concurrent.ConcurrentHashMap<Network, NetworkCapabilities>()
    private var cellularRequestCallback: ConnectivityManager.NetworkCallback? = null
    private var cellularRequestNetwork: Network? = null
    private val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()
    private val callback = object : ConnectivityManager.NetworkCallback() {
        // Capabilities and link properties arrive after onAvailable. Reading them synchronously
        // here races the framework, especially while acquiring cellular alongside Wi-Fi.

        override fun onLost(network: Network) {
            knownCapabilities.remove(network)
            handleLost(network)
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) {
            val previous = knownCapabilities.put(network, NetworkCapabilities(networkCapabilities))
            if (networkCapabilities.isUsableUnderlyingNetwork()) {
                // Signal strength and bandwidth frequently change on mobile data. Only
                // routing changes need a new snapshot. DNS updates arrive with the links.
                if (previous != null && previous.isUsableUnderlyingNetwork() &&
                    transportRank(previous) == transportRank(networkCapabilities) &&
                    previous.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ==
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    previous.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) ==
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                ) return
                handleAvailable(network)
            } else if (previous.isUsableUnderlyingNetwork()) {
                handleLost(network)
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (knownCapabilities[network].isUsableUnderlyingNetwork()) {
                handleAvailable(network)
            }
        }
    }

    fun bootstrapDnsServer(network: Network, current: String? = null): String? =
        retainOrSelectBootstrapDnsServer(
            connectivityManager.getLinkProperties(network)?.dnsServers.orEmpty(),
            current,
        )

    suspend fun awaitBootstrapDnsServer(network: Network): String? {
        // onAvailable can precede LinkProperties, especially for a requested cellular network.
        repeat(BOOTSTRAP_DNS_RETRIES) {
            bootstrapDnsServer(network)?.let { return it }
            delay(BOOTSTRAP_DNS_RETRY_DELAY_MS)
        }
        return bootstrapDnsServer(network)
    }

    fun isUsable(network: Network?): Boolean =
        network != null && connectivityManager.getNetworkCapabilities(network).isUsableUnderlyingNetwork()

    fun hasValidatedAlternative(
        requirement: TunnelNetworkRequirement = TunnelNetworkRequirement.ANY,
        excluding: Network?,
    ): Boolean = connectivityManager.allNetworks.any { network ->
        if (network == excluding) return@any false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return@any false
        capabilities.isUsableUnderlyingNetwork() &&
            capabilities.matches(requirement) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun activeNetwork(
        requirement: TunnelNetworkRequirement = TunnelNetworkRequirement.ANY,
        current: Network? = null,
        currentHealthy: Boolean = true,
    ): Network? {
        val candidates = connectivityManager.allNetworks.mapNotNull { network ->
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!capabilities.isUsableUnderlyingNetwork() || !capabilities.matches(requirement)) {
                return@mapNotNull null
            }
            UnderlyingNetworkCandidate(
                network = network,
                handle = network.networkHandle,
                validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                transportRank = transportRank(capabilities),
            )
        }
        return selectPreferredUnderlyingNetwork(candidates, current, currentHealthy)
    }

    suspend fun acquireNetwork(requirement: TunnelNetworkRequirement): Network? =
        if (requiresDedicatedCellularRequest(requirement)) {
            acquireCellularNetwork()
        } else {
            activeNetwork(requirement)
        }

    /**
     * Actively requests and retains cellular even while Wi-Fi is the default network. The callback
     * remains registered for the relay session and is released by [releaseCellularNetwork].
     */
    private suspend fun acquireCellularNetwork(): Network? = suspendCancellableCoroutine { continuation ->
        releaseCellularNetwork()
        val completed = AtomicBoolean(false)
        val cellularRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cellularCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                if (!isCurrentCellularCallback(this)) return
                if (networkCapabilities.isUsableUnderlyingNetwork() &&
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                ) {
                    synchronized(cellularRequestLock) {
                        cellularRequestNetwork = network
                    }
                    if (completed.compareAndSet(false, true) && continuation.isActive) {
                        continuation.resume(network)
                    } else {
                        handleAvailable(network)
                    }
                }
            }

            override fun onLost(network: Network) {
                if (!isCurrentCellularCallback(this)) return
                synchronized(cellularRequestLock) {
                    if (cellularRequestNetwork == network) cellularRequestNetwork = null
                }
                handleLost(network)
            }

            override fun onUnavailable() {
                if (!isCurrentCellularCallback(this)) return
                if (completed.compareAndSet(false, true) && continuation.isActive) {
                    continuation.resume(null)
                }
                releaseCellularNetwork(this)
            }
        }
        synchronized(cellularRequestLock) {
            cellularRequestCallback = cellularCallback
        }
        continuation.invokeOnCancellation {
            if (!completed.get()) releaseCellularNetwork(cellularCallback)
        }
        runCatching {
            connectivityManager.requestNetwork(
                cellularRequest,
                cellularCallback,
                CELLULAR_REQUEST_TIMEOUT_MS,
            )
        }.onFailure {
            if (completed.compareAndSet(false, true) && continuation.isActive) {
                continuation.resume(null)
            }
            releaseCellularNetwork(cellularCallback)
        }
    }

    fun releaseCellularNetwork() {
        releaseCellularNetwork(expectedCallback = null)
    }

    private fun releaseCellularNetwork(
        expectedCallback: ConnectivityManager.NetworkCallback?,
    ) {
        val callback = synchronized(cellularRequestLock) {
            if (expectedCallback != null && cellularRequestCallback !== expectedCallback) {
                return
            }
            cellularRequestNetwork = null
            cellularRequestCallback.also { cellularRequestCallback = null }
        }
        callback?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
    }

    private fun isCurrentCellularCallback(
        callback: ConnectivityManager.NetworkCallback,
    ): Boolean = synchronized(cellularRequestLock) {
        cellularRequestCallback === callback
    }

    internal fun reportedCapabilities(network: Network): NetworkCapabilities? = knownCapabilities[network]

    fun isCompatible(network: Network, requirement: TunnelNetworkRequirement): Boolean =
        requirement == TunnelNetworkRequirement.ANY ||
            connectivityManager.getNetworkCapabilities(network)?.matches(requirement) == true

    private fun NetworkCapabilities.matches(requirement: TunnelNetworkRequirement): Boolean =
        when (requirement) {
            TunnelNetworkRequirement.ANY -> true
            TunnelNetworkRequirement.CELLULAR_ALLOWLIST -> hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }

    fun isCellular(network: Network): Boolean =
        connectivityManager.getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true

    fun isValidated(network: Network): Boolean =
        connectivityManager.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    private fun transportRank(capabilities: NetworkCapabilities): Int = when {
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
        else -> 0
    }

    @Synchronized fun start() {
        if (started) return
        connectivityManager.registerNetworkCallback(request, callback)
        started = true
    }

    @Synchronized fun stop(releaseCellular: Boolean = true) {
        if (releaseCellular) releaseCellularNetwork()
        if (started) {
            runCatching { connectivityManager.unregisterNetworkCallback(callback) }
            started = false
            knownCapabilities.clear()
        }
    }

    private fun NetworkCapabilities?.isUsableUnderlyingNetwork(): Boolean =
        this != null &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
                hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)) &&
            !hasTransport(NetworkCapabilities.TRANSPORT_VPN)

    private companion object {
        const val CELLULAR_REQUEST_TIMEOUT_MS = 15_000
        const val BOOTSTRAP_DNS_RETRIES = 5
        const val BOOTSTRAP_DNS_RETRY_DELAY_MS = 200L
    }
}

internal fun requiresDedicatedCellularRequest(requirement: TunnelNetworkRequirement): Boolean =
    requirement == TunnelNetworkRequirement.CELLULAR_ALLOWLIST

internal data class UnderlyingNetworkCandidate<T>(
    val network: T,
    val handle: Long,
    val validated: Boolean,
    val transportRank: Int,
)

/**
 * Selects the best underlying physical network with hysteresis for a live [current] network:
 * - Never leaves a still-present [current] network for an unvalidated alternative.
 * - Preserves [current] across equal-rank ties (dual-SIM, dual-band Wi-Fi) regardless of
 *   `allNetworks` iteration order.
 * - While [currentHealthy] is true, ignores transient `NET_CAPABILITY_VALIDATED` flicker on
 *   [current] against same-or-lower-priority networks (e.g. flaky captive/gstatic validation),
 *   while still upgrading to a strictly higher-priority validated transport (e.g. Cellular -> Wi-Fi)
 *   or failing over once [currentHealthy] becomes false.
 */
internal fun <T> selectPreferredUnderlyingNetwork(
    candidates: List<UnderlyingNetworkCandidate<T>>,
    current: T? = null,
    currentHealthy: Boolean = true,
): T? {
    if (candidates.isEmpty()) return null
    val bestValidated = candidates
        .filter { it.validated }
        .maxWithOrNull(underlyingCandidateComparator(current))
    val currentCandidate = current?.let { target -> candidates.firstOrNull { it.network == target } }
    if (currentCandidate != null) {
        if (currentCandidate.validated) {
            return if (bestValidated != null && bestValidated.transportRank > currentCandidate.transportRank) {
                bestValidated.network
            } else {
                currentCandidate.network
            }
        }
        if (bestValidated == null) return currentCandidate.network
        if (currentHealthy && bestValidated.transportRank <= currentCandidate.transportRank) {
            return currentCandidate.network
        }
        return bestValidated.network
    }
    return bestValidated?.network ?: candidates.maxWithOrNull(underlyingCandidateComparator(current = null))?.network
}

private fun <T> underlyingCandidateComparator(current: T?): Comparator<UnderlyingNetworkCandidate<T>> =
    compareBy<UnderlyingNetworkCandidate<T>>(
        { if (it.validated) 1 else 0 },
        { it.transportRank },
        { if (current != null && it.network == current) 1 else 0 },
        { it.handle },
    )
