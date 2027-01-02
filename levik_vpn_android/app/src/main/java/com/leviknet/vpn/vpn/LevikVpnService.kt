package com.leviknet.vpn.vpn

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.LevikVpnApplication
import com.leviknet.vpn.MainActivity
import com.leviknet.vpn.R
import com.leviknet.vpn.core.logger.AppLogger
import com.leviknet.vpn.core.notification.AppIconArtwork
import com.leviknet.vpn.core.network.ApiException
import com.leviknet.vpn.core.network.WhitelistMode
import com.leviknet.vpn.core.platform.FavoriteNodes
import com.leviknet.vpn.core.platform.awaitDelayOrWake
import com.leviknet.vpn.core.platform.awaitElapsedRealtime
import com.leviknet.vpn.core.security.SecureFileStore
import com.leviknet.vpn.core.sharing.SharingController
import com.leviknet.vpn.core.sharing.SharingConfig
import com.leviknet.vpn.core.sharing.SharingConfigException
import com.leviknet.vpn.core.sharing.SharingHostSession
import com.leviknet.vpn.core.sharing.SharingInvitation
import com.leviknet.vpn.core.sharing.SharingGuestState
import com.leviknet.vpn.core.sharing.SharingNetworks
import com.leviknet.vpn.core.sharing.SharingStateStore
import com.leviknet.vpn.core.sharing.freeLocalPort
import com.leviknet.vpn.core.telemetry.AttemptCause
import com.leviknet.vpn.core.telemetry.AttemptStage
import com.leviknet.vpn.core.telemetry.EndBy
import com.leviknet.vpn.core.telemetry.NetworkState
import com.leviknet.vpn.core.telemetry.NetworkType
import com.leviknet.vpn.core.telemetry.PowerState
import com.leviknet.vpn.core.telemetry.RecoveryAction
import com.leviknet.vpn.core.telemetry.SessionTrigger
import com.leviknet.vpn.core.telemetry.TelemetrySessionSettings
import com.leviknet.vpn.core.telemetry.TsubasaTelemetryStage
import com.leviknet.vpn.core.telemetry.safeTelemetryCode
import com.leviknet.vpn.core.telemetry.isBatteryUnrestricted
import com.leviknet.vpn.core.telemetry.telemetryNetworkType
import com.leviknet.vpn.data.DnsProvider
import com.leviknet.vpn.data.AppAdBlockMode
import com.leviknet.vpn.data.RoutingPreset
import com.leviknet.vpn.data.SplitTunnelMode
import com.leviknet.vpn.data.hasUsableYandexAuth
import com.leviknet.vpn.data.isActiveAt
import com.leviknet.vpn.data.isRelayAccessDenied
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class LevikVpnService : VpnService() {
    private val coreOwner = NEXT_CORE_OWNER.incrementAndGet()
    // A failed background job (a receipt, a probe) is logged; it must never kill the process and the tunnel with it.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, failure ->
        AppLogger.w(LOG_TAG, "Background service job failed: ${failure.javaClass.simpleName}")
    })
    private val serviceCommands = VpnServiceCommands(serviceScope)
    private val connectionMutex = Mutex()
    private data class NetworkChangeTarget(val network: Network?, val dns: String?, val returnToRegular: Boolean)
    private val networkChanges = NetworkChangeCoordinator<NetworkChangeTarget>()
    private val networkEvents = Channel<Long>(Channel.CONFLATED)
    @Volatile private var connectingServer: TunnelServer? = null
    @Volatile private var handoverServer: TunnelServer? = null
    // Kept across superseding handovers; a cancelled old attempt must not remove the traffic barrier.
    private val handoverTun = AtomicReference<ParcelFileDescriptor?>(null)
    private val mobileEvaluationMutex = Mutex()
    private val mobileSwitchPolicy = MobileServerSwitchPolicy()
    private val tunnelHealthPolicy = TunnelHealthPolicy(
        requiredFailureRounds = AUTO_HEALING_FAILURE_ROUNDS,
        networkGraceMs = AUTO_HEALING_NETWORK_GRACE_MS,
        recoveryCooldownMs = AUTO_HEALING_RECOVERY_COOLDOWN_MS,
        candidateBackoffMs = AUTO_HEALING_CANDIDATE_BACKOFF_MS,
    )
    private val lifecycleGate = ReentrantLock()
    private val destroyed = AtomicBoolean(false)
    private val stopAbandoned = AtomicBoolean(false)
    private val underlyingNetwork = AtomicReference<Network?>(null)
    private val container by lazy {
        (application as LevikVpnApplication).container
    }
    private val networkMonitor by lazy {
        NetworkMonitor(
            context = this,
            handleAvailable = ::onNetworkAvailable,
            handleLost = ::onNetworkLost,
        )
    }
    private val networkBindingCheck = NetworkBindingCheck<Network>(isUsable = { networkMonitor.isUsable(it) }) { current ->
        // Ask for a validation-loss check once even if the corresponding callback was missed.
        // The handover itself still applies the live tunnel's hysteresis and carrier policy.
        val preferred = networkMonitor.activeNetwork(
            current = current,
            currentHealthy = validationLossCheckedNetwork == current && effectiveCurrentNetworkHealthy(),
        )
        if (preferred != null && preferred != current && current != null &&
            currentServer?.networkRequirement == TunnelNetworkRequirement.CELLULAR_ALLOWLIST &&
            !shouldReturnToRegularNetwork(preferred) && networkMonitor.isUsable(current)
        ) current else preferred
    }

    private var tunInterface: ParcelFileDescriptor? = null
    private var currentEngineRequest: TunnelEngineRequest? = null
    @Volatile private var currentPreparedSession: PreparedTunnelEngineSession? = null
    @Volatile private var currentEngineAttempt: Any? = null
    @Volatile private var currentEngine: TunnelEngineAdapter? = null
    @Volatile private var currentServer: TunnelServer? = null
    private var currentSubscriptionId: String? = null
    @Volatile
    private var currentServerName: String? = null
    @Volatile private var currentNetwork: Network? = null
    @Volatile private var coreBoundNetwork: Network? = null
    @Volatile private var currentBootstrapDnsServer: String? = null
    @Volatile private var currentNetworkHealthy = true
    @Volatile private var validationLossCheckedNetwork: Network? = null
    @Volatile private var lastValidationLossWakeAtMs = 0L
    @Volatile
    private var coreRunning = false
    @Volatile
    private var lockdownActive = false
    @Volatile private var coreLease: Long? = null
    private val wakeLockGuard = Any()
    private var transitionWakeLock: PowerManager.WakeLock? = null
    private var transitionWakeLockRefs = 0
    private val autoHealingWake = Channel<Unit>(Channel.CONFLATED)
    private val sharingHostWake = Channel<Unit>(Channel.CONFLATED)
    private val sharingGuestWake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var lastRxProgressAtMs = 0L
    @Volatile private var totalRxBytesForPassiveHealth = 0L
    @Volatile private var totalTxBytesForPassiveHealth = 0L
    @Volatile private var lastFreezeSuspectedAtMs = 0L
    @Volatile private var reconnectJob: Job? = null
    private var statsJob: Job? = null
    private var profileExpiryJob: Job? = null
    private var activeProfileDeadline: MonotonicCredentialDeadline? = null
    private var admittedYandexAuth: YandexProviderAuth? = null
    @Volatile private var autoHealingJob: Job? = null
    private var serviceRouteConfig: ServiceRouteConfig? = null
    private var serviceRouteRuntime: ServiceRouteRuntime? = null
    private var serviceRouteReporter: (suspend (ServiceRouteReport) -> Unit)? = null
    @Volatile private var smartAutoLiveConfig: SmartAutoLiveConfig? = null
    @Volatile private var privateTrafficProbe: SmartRouteProbeConfig? = null
    @Volatile private var smartAutoLiveRuntime: SmartAutoLiveRuntime? = null
    @Volatile private var hotSwitchOwner: HotSwitchMainOwner? = null
    private var hotSwitchControl: ServiceRouteControl? = null
    private var hotSwitchProfile: PreparedTunnelProfile? = null
    private var hotSwitchContexts: Map<String, String> = emptyMap()
    private var hotSwitchJob: Job? = null
    private val hotSwitchIntent = AtomicLong()
    private data class RequiredConnectionTarget(val subscriptionId: String, val serverId: String)
    @Volatile private var smartAutoNativeProbes: List<NativeRouteProbe> = emptyList()
    private var relayEntitlementWatchdogJob: Job? = null
    private var yandexRefreshJob: Job? = null
    @Volatile private var connectionJob: Job? = null
    private var pauseJob: Job? = null
    @Volatile private var mobileAutomationJob: Job? = null
    @Volatile
    private var pendingRegularNetwork: Network? = null
    @Volatile private var trafficCheckJob: Job? = null
    private var deviceWakeObserverJob: Job? = null
    @Volatile private var sharingHost: SharingHostSession? = null
    private var sharingHostDeadlineMs = 0L
    @Volatile private var sharingGuest: SharingInvitation? = null
    private var sharingMonitorJob: Job? = null
    private var sharingGuestHealthPort = 0
    private var sharingGuestDeadlineMs = 0L
    private var sharingTrafficControl: SharingTrafficControl? = null
    /** Smart Auto's protocol ladder since the user connected; a new network starts it over. */
    private val smartLadder = SmartLadder()
    private val freezeDetector = TunnelFreezeDetector()
    /** Mobile servers tried under allowlists since they came on; apart from the protocol ladder. */
    private val allowlistLadder = SmartLadder(maxClimbs = ALLOWLIST_MAX_CLIMBS)
    /** The user chose a regular server under allowlists: kept until the network changes. */
    @Volatile
    private var allowlistOverride = false
    @Volatile
    private var lastWhitelistMode = WhitelistMode.UNKNOWN

    /** The mobile server left when allowlists seemed to end, and on which network: the way back. */
    private var allowlistOffSource: Pair<String, Network>? = null

    /** A mobile network where that move carried nothing: its "allowlists ended" is not believed until then. */
    private var allowlistHold: Pair<Network, Long>? = null
    private val allowlistProbeSchedule = AllowlistProbeSchedule()
    /** Wakes the probe loop early: the tunnel struggles, which allowlists coming on look like. */
    private val allowlistProbeWake = Channel<Unit>(Channel.CONFLATED)
    private var automaticRollbackServerId: String? = null
    private var automaticTargetServerId: String? = null
    @Volatile
    private var pendingAutoFallback: PendingAutoFallback? = null
    private val telemetry get() = container.connectionTelemetry
    // Why the next tunnel start happens; set by whoever schedules it.
    @Volatile
    private var nextAttemptCause = AttemptCause.INITIAL
    private val telemetryNetworks = ConcurrentHashMap.newKeySet<Network>()
    private val pauseResumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_PAUSE_RESUME_ALARM) return
            if (destroyed.get() || serviceCommands.isStopping) return
            if (pauseJob == null && VpnStateStore.state.value.state != VpnConnectionState.PAUSED) return
            serviceCommands.requestConnection(true)
            serviceScope.launch {
                resumeConnection()
            }
        }
    }

    private fun acquireTransitionWakeLock() {
        synchronized(wakeLockGuard) {
            transitionWakeLockRefs += 1
            runCatching {
                val lock = transitionWakeLock ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "LevikVPN:VpnTransitionWakeLock",
                    )?.apply {
                        setReferenceCounted(false)
                    }?.also { transitionWakeLock = it }
                lock?.acquire(TRANSITION_WAKELOCK_TIMEOUT_MS)
            }
        }
    }

    private fun releaseTransitionWakeLock() {
        synchronized(wakeLockGuard) {
            if (transitionWakeLockRefs > 0) transitionWakeLockRefs -= 1
            if (transitionWakeLockRefs == 0) {
                runCatching {
                    if (transitionWakeLock?.isHeld == true) {
                        transitionWakeLock?.release()
                    }
                }
                transitionWakeLock = null
            }
        }
    }

    private fun releaseAllWakeLocks() {
        synchronized(wakeLockGuard) {
            transitionWakeLockRefs = 0
            runCatching {
                if (transitionWakeLock?.isHeld == true) {
                    transitionWakeLock?.release()
                }
            }
            transitionWakeLock = null
        }
    }

    private fun pauseResumePendingIntent(): PendingIntent {
        val intent = Intent(ACTION_PAUSE_RESUME_ALARM).setPackage(packageName)
        return PendingIntent.getBroadcast(
            this,
            REQUEST_PAUSE_ALARM,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun schedulePauseResumeAlarm(durationMs: Long) {
        if (durationMs <= 0L) return
        runCatching {
            val manager = getSystemService(AlarmManager::class.java) ?: return
            val triggerAt = SystemClock.elapsedRealtime() + durationMs
            manager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                pauseResumePendingIntent(),
            )
        }
    }

    private fun cancelPauseResumeAlarm() {
        runCatching {
            getSystemService(AlarmManager::class.java)?.cancel(pauseResumePendingIntent())
        }
    }

    // The protector is bound to this exact physical network for the lifetime of the engine.
    private fun tsubasaTransport(network: Network, server: TunnelServer): TsubasaTransport {
        if (server.engine != TunnelEngineKind.LEVIK_TSUBASA) return TsubasaTransport.OTHER
        val caps = getSystemService(ConnectivityManager::class.java).getNetworkCapabilities(network)
            ?: return TsubasaTransport.OTHER
        return TsubasaTransport.physical(
            wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            mobile = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
        )
    }

    private fun turboPathFactory(
        network: Network,
        server: TunnelServer,
        engineAttempt: Any,
    ): ((suspend () -> Boolean) -> TsubasaSecondaryPath)? {
        if (server.engine != TunnelEngineKind.LEVIK_TSUBASA || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ) return null
        return { rebind ->
            val primary = fileDescriptorProtector(network, server)
            TurboRadioLease(
                scope = serviceScope,
                enabled = container.settings.turboCellular,
                requestRadio = { turboCellularNetwork(this, network) },
                bindPrimary = { fd -> primary.protectAndBind(fd) },
                bindRadio = { secondary, fd ->
                    currentNetwork == network && networkMonitor.isUsable(secondary) &&
                        fileDescriptorProtector(secondary, server).protectAndBind(fd)
                },
                updateUnderlying = { secondary ->
                    if (currentEngineAttempt === engineAttempt && currentNetwork == network && !destroyed.get()) {
                        val networks = if (secondary == null) arrayOf(network) else arrayOf(network, secondary)
                        runCatching { setUnderlyingNetworks(networks) }
                    }
                },
                rebind = rebind,
                onDisableFailed = { onTunnelEngineTerminalFailure("tsubasa_network_changed", engineAttempt) },
                powerSave = container.powerState.powerSave,
                deviceIdle = container.powerState.deviceIdle,
                interactive = container.powerState.interactive,
            )
        }
    }

    private fun fileDescriptorProtector(network: Network, server: TunnelServer): TunnelFileDescriptorProtector {
        val bindingFailureLogged = AtomicBoolean(false)
        // A TUIC server is a regular server: binding is best-effort exactly as for Xray.
        val requireBinding = server.engine !in setOf(TunnelEngineKind.XRAY, TunnelEngineKind.LEVIK_TUIC) ||
            server.networkRequirement != TunnelNetworkRequirement.ANY
        return TunnelFileDescriptorProtector { fd ->
            protectTunnelSocket(
                fd = fd,
                requireNetworkBinding = requireBinding,
                protect = ::protect,
                bind = { socketFd ->
                    // Duplicate the borrowed descriptor; adoptFd violates fdsan ownership.
                    ParcelFileDescriptor.fromFd(socketFd).use { pfd ->
                        network.bindSocket(pfd.fileDescriptor)
                    }
                },
                onBindingFailure = { error ->
                    if (bindingFailureLogged.compareAndSet(false, true)) {
                        AppLogger.w(LOG_TAG, "Socket network binding failed " +
                            "(${error.javaClass.simpleName}); required=$requireBinding")
                    }
                },
            )
        }
    }

    private fun clearSharing() {
        sharingTrafficControl?.close()
        sharingTrafficControl = null
        sharingMonitorJob?.cancel()
        sharingMonitorJob = null
        sharingHost = null
        sharingHostDeadlineMs = 0L
        sharingGuest = null
        sharingGuestHealthPort = 0
        SharingStateStore.clear()
    }

    private fun sharingError(message: String) {
        SharingStateStore.update { it.copy(busy = false, error = message) }
        if (!coreRunning && connectionJob?.isActive != true && sharingGuest == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun handleSharingCommand(action: String, intent: Intent?) {
        when (action) {
            SharingController.START_HOST -> {
                if (BuildConfig.IS_PLAY_DISTRIBUTION || !coreRunning || lockdownActive || sharingGuest != null ||
                    currentServer?.engine != TunnelEngineKind.XRAY || serviceCommands.isStopping) {
                    sharingError(getString(R.string.sharing_unsupported_mode))
                    return
                }
                val address = intent?.getStringExtra(SharingController.ADDRESS).orEmpty()
                val host = runCatching { SharingHostSession.create(address, Build.MODEL, filesDir) }.getOrNull()
                if (host == null) { sharingError(getString(R.string.sharing_host_start_failed)); return }
                sharingHost = host
                sharingHostDeadlineMs = SystemClock.elapsedRealtime() + SharingInvitation.MAX_LIFETIME_MS
                SharingStateStore.update { it.copy(busy = true, error = null, host = host.snapshot(), guest = null) }
                restartSharingHost()
            }
            SharingController.STOP_HOST -> {
                if (sharingHost == null) {
                    SharingStateStore.update { it.copy(host = null, busy = false) }
                    if (!coreRunning && sharingGuest == null && connectionJob?.isActive != true) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
                    return
                }
                sharingHost = null
                SharingStateStore.update { it.copy(host = null, busy = true, error = null) }
                restartSharingHost()
            }
            SharingController.CONNECT_GUEST -> {
                if (BuildConfig.IS_PLAY_DISTRIBUTION) { sharingError(getString(R.string.sharing_guest_direct_only)); return }
                val invite = runCatching { SharingInvitation.parse(intent?.getStringExtra(SharingController.INVITATION).orEmpty()) }.getOrNull()
                if (invite == null) { sharingError(getString(R.string.sharing_guest_invalid)); return }
                if (guestWifiNetwork(invite.host) == null) { sharingError(getString(R.string.sharing_guest_requires_wifi)); return }
                clearSharing()
                sharingGuest = invite
                sharingGuestDeadlineMs = SystemClock.elapsedRealtime() + (invite.expiresAt - System.currentTimeMillis()).coerceAtLeast(0)
                serviceCommands.requestConnection(true)
                connectionJob?.cancel()
                reconnectJob?.cancel()
                pauseJob?.cancel()
                SharingStateStore.update { it.copy(busy = true, guest = SharingGuestState(invite.name, invite.expiresAt)) }
                connectionJob = serviceScope.launch {
                    stopConnection(stopService = false)
                    connectGuestSession(invite)
                }
            }
            SharingController.DISCONNECT_GUEST -> {
                if (sharingGuest == null) {
                    if (!coreRunning && connectionJob?.isActive != true) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
                    return
                }
                clearSharing()
                serviceCommands.requestConnection(false)
                connectionJob?.cancel()
                serviceCommands.enqueueStop(STOP_STUCK_AFTER_MS, ::abandonStuckStop) { stopConnection(stopService = true) }
            }
        }
    }

    private fun restartSharingHost() {
        connectionJob?.cancel()
        reconnectJob?.cancel()
        retireHotSwitch()
        connectionJob = serviceScope.launch {
            stopConnection(stopService = false)
            connect()
            SharingStateStore.update { it.copy(busy = false,
                error = if (sharingHost != null && !coreRunning) getString(R.string.sharing_host_paused) else it.error) }
        }
    }

    private fun startHostSharingMonitor(host: SharingHostSession) {
        sharingMonitorJob?.cancel()
        sharingHostWake.tryReceive()
        val deadline = sharingHostDeadlineMs
        sharingMonitorJob = serviceScope.launch {
            while (sharingHost === host && isActive) {
                val now = SystemClock.elapsedRealtime()
                val remainingMs = (deadline - now).coerceAtLeast(0L)
                if (remainingMs == 0L || host.invitation.host !in SharingNetworks.localAddresses()) {
                    handleSharingCommand(SharingController.STOP_HOST, null)
                    SharingStateStore.update { it.copy(error = getString(R.string.sharing_host_ended)) }
                    return@launch
                }
                val screenOff = !container.powerState.interactive.value
                val checkInterval = if (screenOff) SHARING_HOST_SCREEN_OFF_CHECK_INTERVAL_MS else SHARING_HOST_CHECK_INTERVAL_MS
                val waitMs = minOf(remainingMs, checkInterval)
                awaitDelayOrWake(
                    timeoutMs = waitMs,
                    wake = sharingHostWake,
                    interactive = container.powerState.interactive,
                    waitForInteractive = screenOff && waitMs > SHARING_HOST_CHECK_INTERVAL_MS,
                    minInteractiveDelayMs = if (screenOff && waitMs > SHARING_HOST_CHECK_INTERVAL_MS) {
                        minOf(remainingMs, SHARING_HOST_CHECK_INTERVAL_MS)
                    } else 0L,
                )
            }
        }
    }

    /** A guest relay is reachable only through its Wi-Fi subnet, even when Android prefers LTE. */
    private fun guestWifiNetwork(host: String): Network? {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return null
        val target = runCatching { InetAddress.getByName(host).address }.getOrNull()?.takeIf { it.size == 4 } ?: return null
        return manager.allNetworks.firstOrNull { network ->
            val caps = manager.getNetworkCapabilities(network)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                manager.getLinkProperties(network)?.linkAddresses.orEmpty().any { local ->
                    val bytes = local.address.address
                    local.address is Inet4Address && bytes.indices.all { index ->
                        val bits = (local.prefixLength - index * 8).coerceIn(0, 8)
                        val mask = (0xff shl (8 - bits)) and 0xff
                        (bytes[index].toInt() and mask) == (target[index].toInt() and mask)
                    }
                }
        }
    }

    private suspend fun connectGuestSession(invite: SharingInvitation) = connectionMutex.withLock {
        acquireTransitionWakeLock()
        try {
            check(sharingGuest === invite && !destroyed.get())
            checkDisclosureConsent()
            val network = guestWifiNetwork(invite.host) ?: error("wifi unavailable")
            sharingGuestHealthPort = freeLocalPort()
            val tun = Builder().setSession("Levik · ${invite.name}").setMtu(1400)
                .addAddress("10.89.0.2", 30).addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1").addDnsServer("8.8.8.8")
                // Transport sockets belong to Levik, are excluded from TUN and bound to Wi-Fi.
                // No IPv6 address/route/allowFamily: Android blocks IPv6 instead of leaking it.
                .addDisallowedApplication(packageName).setBlocking(true).establish()
                ?: error("vpn permission unavailable")
            tunInterface = tun
            startGuestCore(invite, network, tun)
            currentServerName = invite.name
            SharingStateStore.update { it.copy(busy = false, error = null) }
            VpnStateStore.set(coreOwner, VpnSnapshot(state = VpnConnectionState.CONNECTING, serverName = invite.name))
            showForeground(VpnConnectionState.CONNECTING, invite.name)
            startGuestMonitor(invite)
        } catch (error: CancellationException) {
            stopCoreAndTun()
            throw error
        } catch (_: Exception) {
            // Keep an established TUN present: failed native start must not restore direct access.
            coreRunning = false
            coreBoundNetwork = null
            SharingStateStore.update { it.copy(busy = false, error = getString(R.string.sharing_guest_connect_failed), guest = it.guest?.copy(connected = false)) }
            VpnStateStore.set(coreOwner, VpnSnapshot(state = if (tunInterface != null) VpnConnectionState.LOCKDOWN else VpnConnectionState.ERROR, failure = VpnFailure.NETWORK))
            showForeground(VpnConnectionState.LOCKDOWN, invite.name)
        } finally {
            releaseTransitionWakeLock()
        }
    }

    private suspend fun startGuestCore(invite: SharingInvitation, network: Network, tun: ParcelFileDescriptor) {
        require(SystemClock.elapsedRealtime() < sharingGuestDeadlineMs)
        currentEngine?.stop(coreOwner, currentPreparedSession, coreLease)
        coreRunning = false
        coreBoundNetwork = null
        coreLease = null
        val request = TunnelEngineRequest.Xray(
            XrayConfigFactory { fd -> SharingConfig.guest(invite, fd, sharingGuestHealthPort, container.json) },
            xrayTunPlan(primaryDns = "1.1.1.1", secondaryDns = "8.8.8.8", ipv6Enabled = false),
        )
        val engine = container.tunnelEngineRegistry.require(TunnelEngineKind.XRAY)
        val prepared = engine.prepare(coreOwner, request, TunnelEngineEnvironment(
            network = network,
            protector = TunnelFileDescriptorProtector { fd -> protectTunnelSocket(fd, requireNetworkBinding = true,
                protect = ::protect, bind = { borrowed -> ParcelFileDescriptor.fromFd(borrowed).use { network.bindSocket(it.fileDescriptor) } },
                onBindingFailure = {}) },
            dnsServer = null,
            unboundSocketProtector = { fd -> protectUnboundTunnelSocket(fd, ::protect) },
            listenerSocketProtector = { fd -> protectUnboundTunnelSocket(fd, ::protect) },
        ))
        currentEngineRequest = request
        currentPreparedSession = prepared
        currentEngine = engine
        currentNetwork = network
        underlyingNetwork.set(network)
        check(setUnderlyingNetworks(arrayOf(network)))
        coreLease = engine.start(coreOwner, prepared, AndroidTunnelFileDescriptorHandle(tun))
        coreBoundNetwork = network
        coreRunning = true
    }

    private fun startGuestMonitor(invite: SharingInvitation) {
        sharingMonitorJob?.cancel()
        sharingGuestWake.tryReceive()
        sharingMonitorJob = serviceScope.launch {
            var lastNotifiedState: VpnConnectionState? = null
            var steadyConnectedRounds = 0
            while (sharingGuest === invite && isActive) {
                val expired = SystemClock.elapsedRealtime() >= sharingGuestDeadlineMs
                val network = if (expired) null else guestWifiNetwork(invite.host)
                if (network == null) {
                    connectionMutex.withLock {
                        currentEngine?.stop(coreOwner, currentPreparedSession, coreLease)
                        coreLease = null; coreRunning = false; coreBoundNetwork = null; currentNetwork = null
                    }
                } else if (!coreRunning || currentNetwork != network) {
                    connectionMutex.withLock {
                        runCatching { tunInterface?.let { startGuestCore(invite, network, it) } }
                    }
                }
                val connected = !expired && coreRunning && guestProbe()
                if (sharingGuest !== invite) return@launch
                steadyConnectedRounds = if (connected) (steadyConnectedRounds + 1).coerceAtMost(10) else 0
                SharingStateStore.update { it.copy(guest = it.guest?.copy(connected = connected), error = when {
                    expired -> getString(R.string.sharing_guest_expired)
                    connected -> null
                    else -> getString(R.string.sharing_guest_waiting_protected)
                }) }
                val nextState = if (connected) VpnConnectionState.CONNECTED else VpnConnectionState.LOCKDOWN
                VpnStateStore.update(coreOwner) { it.copy(state = nextState, serverName = invite.name) }
                if (nextState != lastNotifiedState) {
                    lastNotifiedState = nextState
                    showForeground(nextState, invite.name)
                }
                if (expired) return@launch
                val interactive = container.powerState.interactive.value
                val waitMs = sharingGuestProbeIntervalMs(connected, steadyConnectedRounds, interactive)
                val screenOffSteady = connected && steadyConnectedRounds >= 2 && !interactive
                val interactiveWaitMs = sharingGuestProbeIntervalMs(connected, steadyConnectedRounds, interactive = true)
                awaitDelayOrWake(
                    timeoutMs = waitMs,
                    wake = sharingGuestWake,
                    interactive = container.powerState.interactive,
                    waitForInteractive = screenOffSteady,
                    minInteractiveDelayMs = if (screenOffSteady) interactiveWaitMs else 0L,
                )
            }
        }
    }

    private fun guestProbe(): Boolean = runCatching {
        val connection = URL("https://captive.apple.com/hotspot-detect.html")
            .openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", sharingGuestHealthPort))) as HttpURLConnection
        try {
            connection.connectTimeout = 3_000; connection.readTimeout = 3_000
            connection.instanceFollowRedirects = false; connection.useCaches = false
            connection.responseCode == 200
        } finally { connection.disconnect() }
    }.getOrDefault(false)

    override fun onCreate() {
        super.onCreate()
        AppLogger.i(LOG_TAG, "LevikVpnService onCreate")
        container.tunnelEngineRegistry.claimOwner(coreOwner)
        VpnStateStore.claim(coreOwner)
        ServerPinger.registerSocketProtector(coreOwner, ::protectPingSocket, ::protectPingDatagramSocket)
        createNotificationChannel()
        ContextCompat.registerReceiver(
            this,
            pauseResumeReceiver,
            IntentFilter(ACTION_PAUSE_RESUME_ALARM),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        startDeviceWakeObserver()
        // ConnectivityManager delivers capabilities and links in bursts. Read a fresh
        // snapshot off the callback thread and coalesce updates while one is being handled.
        serviceScope.launch {
            for (generation in networkEvents) {
                if (!serviceCommands.permitsAutomaticConnection(generation)) continue
                try {
                    handleUnderlyingNetworkChange()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: RuntimeException) {
                    AppLogger.w(LOG_TAG, "Network update failed: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    private fun startDeviceWakeObserver() {
        deviceWakeObserverJob?.cancel()
        deviceWakeObserverJob = serviceScope.launch(Dispatchers.IO) {
            val wakeEvents = Channel<Unit>(Channel.CONFLATED)
            val pendingDozeExit = AtomicBoolean(false)
            val pendingScreenOffMs = AtomicLong(0L)
            val screenOffSinceMs = AtomicLong(
                if (container.powerState.interactive.value) 0L else SystemClock.elapsedRealtime(),
            )
            coroutineScope {
                val screenJob = launch {
                    container.powerState.interactive.drop(1).collect { interactive ->
                        notifyCurrentEnginePowerState()
                        if (!interactive) {
                            screenOffSinceMs.set(SystemClock.elapsedRealtime())
                        } else {
                            val offAt = screenOffSinceMs.getAndSet(0L)
                            val offDurationMs = if (offAt > 0L) {
                                (SystemClock.elapsedRealtime() - offAt).coerceAtLeast(0L)
                            } else 0L
                            pendingScreenOffMs.updateAndGet { maxOf(it, offDurationMs) }
                            wakeEvents.trySend(Unit)
                        }
                    }
                }
                val dozeJob = launch {
                    container.powerState.deviceIdle.drop(1).collect { idle ->
                        telemetry.record { it.power(if (idle) PowerState.DOZE_ON else PowerState.DOZE_OFF) }
                        notifyCurrentEnginePowerState()
                        if (!idle) {
                            pendingDozeExit.set(true)
                            wakeEvents.trySend(Unit)
                        }
                    }
                }
                val powerSaveJob = launch {
                    container.powerState.powerSave.drop(1).collect {
                        notifyCurrentEnginePowerState()
                    }
                }
                try {
                    for (ignored in wakeEvents) {
                        val dozeExit = pendingDozeExit.getAndSet(false)
                        val offDurationMs = pendingScreenOffMs.getAndSet(0L)
                        if (destroyed.get() || sharingGuest != null) continue
                        recoverLostNetwork(waking = true)
                        if (!coreRunning || currentNetwork == null || networkChanges.isExecuting()) continue
                        if (shouldTriggerEngineDeviceWake(dozeExit, offDurationMs)) {
                            runCatching { currentEngine?.onDeviceWake(coreOwner, currentPreparedSession) }
                            smartAutoNativeProbes.forEach { probe -> runCatching { probe.onDeviceWake() } }
                        }
                    }
                } finally {
                    screenJob.cancel()
                    dozeJob.cancel()
                    powerSaveJob.cancel()
                    wakeEvents.close()
                }
            }
        }
    }

    private fun notifyCurrentEnginePowerState(
        engine: TunnelEngineAdapter? = currentEngine,
        prepared: PreparedTunnelEngineSession? = currentPreparedSession,
        network: Network? = currentNetwork,
    ) {
        if (!coreRunning || engine == null || prepared == null || destroyed.get()) return
        val primaryCellular = network != null && networkMonitor.isCellular(network)
        runCatching {
            engine.onPowerStateChanged(
                owner = coreOwner,
                prepared = prepared,
                interactive = container.powerState.interactive.value,
                deviceIdle = container.powerState.deviceIdle.value,
                powerSave = container.powerState.powerSave.value,
                primaryCellular = primaryCellular,
            )
        }
    }

    private fun retireIdleEngineProcesses(except: TunnelEngineKind? = null) {
        container.tunnelEngineRegistry.supportedProfileEngines.forEach { kind ->
            if (kind != except) {
                runCatching { container.tunnelEngineRegistry.require(kind).retireIdleProcesses() }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_CONNECT
        if (action == ACTION_SWITCH_SERVER && intent?.hasExtra(EXTRA_MEASURED_REVISION) == true) {
            // Repeat the guard at delivery. OFF, handover, another selection or a newer
            // profile can invalidate an otherwise valid measurement queued by AppPlatform.
            val snapshot = VpnStateStore.state.value
            val targetId = intent.getStringExtra(EXTRA_SERVER_ID)
            val profile = container.repository.tunnelProfile.value
            val target = profile?.servers?.firstOrNull { it.id == targetId }
            if (!coreRunning || serviceCommands.isStopping || serviceCommands.connectionGeneration == null ||
                !snapshot.permitsMeasuredSwitch(intent.getLongExtra(EXTRA_CORE_OWNER, -1), intent.getLongExtra(EXTRA_MEASURED_REVISION, -1)) ||
                snapshot.ownerGeneration != coreOwner || snapshot.serverId != currentServer?.id ||
                networkChanges.hasPendingHandover() || reconnectJob?.isActive == true || target == null ||
                profile.subscriptionId != snapshot.subscriptionId || target.id == snapshot.serverId ||
                target.isMobileServer() != currentServer?.isMobileServer() || protocolDisabled(target) ||
                container.appPlatform.underMaintenance(target)) {
                if (!coreRunning && connectionJob?.isActive != true && !serviceCommands.isStopping) stopSelfResult(startId)
                return START_NOT_STICKY
            }
        }
        if (action in CHECK_ACTIONS && intent != null) {
            val server = currentServer
            val network = currentNetwork
            val snapshot = VpnStateStore.state.value
            if (server != null && network != null && !serviceCommands.isStopping &&
                intent.getLongExtra(EXTRA_CORE_OWNER, -1) == coreOwner &&
                intent.getLongExtra(EXTRA_MEASURED_REVISION, -1) == snapshot.routeRevision &&
                intent.getStringExtra(EXTRA_SUBSCRIPTION_ID) == currentSubscriptionId &&
                intent.getStringExtra(EXTRA_SERVER_ID) == server.id && snapshot.state == VpnConnectionState.CONNECTED) {
                when {
                    snapshot.repair == RepairState.TESTING -> if (action == ACTION_CANCEL_REPAIR) hotSwitchJob?.cancel()
                    action == ACTION_REPAIR && !BuildConfig.IS_PLAY_DISTRIBUTION &&
                        snapshot.connectionCheck() == InternetCheck.BLOCKED -> repairInternet(server, network)
                    action == ACTION_KEEP_REPAIR && snapshot.repair == RepairState.RESTORED &&
                        snapshot.connectionCheck() == InternetCheck.VERIFIED && !container.settings.automaticServer.value -> {
                        val owner = hotSwitchOwner
                        if (owner != null) serviceScope.launch {
                            if (persistLiveMain(owner, server.id) { currentNetwork == network && sourceMatchesLiveProfile(server) }) {
                                VpnStateStore.update(coreOwner) {
                                    if (it.serverId == server.id && it.repair == RepairState.RESTORED) it.copy(repair = RepairState.SAVED) else it
                                }
                            }
                        }
                    }
                    action == ACTION_RECHECK && trafficCheckJob?.isActive != true ->
                        launchTrafficCheck(server, network, 0L, observeOnly = true)
                }
            }
            if (!coreRunning && connectionJob?.isActive != true && !serviceCommands.isStopping) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (action == ACTION_RECONFIGURE_SERVICE_ROUTES && intent != null) {
            val subscriptionId = intent.getStringExtra(EXTRA_SUBSCRIPTION_ID)
            val serverId = intent.getStringExtra(EXTRA_SERVER_ID)
            val owner = intent.getLongExtra(EXTRA_CORE_OWNER, -1L)
            if (subscriptionId != null && serverId != null && owner == coreOwner) {
                reconnectWithServiceRoutes(RequiredConnectionTarget(subscriptionId, serverId))
            }
            if (!coreRunning && connectionJob?.isActive != true && !serviceCommands.isStopping) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        serviceCommands.onStart(startId)
        if (action in SHARING_ACTIONS) {
            showForeground(if (coreRunning) VpnConnectionState.CONNECTED else VpnConnectionState.CONNECTING, currentServerName)
            handleSharingCommand(action, intent)
            return START_NOT_STICKY
        }
        // Account refresh, auto-connect and server changes must never replace a guest's local tunnel.
        if (sharingGuest != null && (action != ACTION_DISCONNECT ||
                intent?.getStringExtra(EXTRA_END_BY) == EndBy.SYSTEM.wire)) return START_NOT_STICKY
        when (action) {
            ACTION_DISCONNECT -> serviceCommands.requestConnection(false)
            ACTION_CONNECT, ACTION_RESUME, ACTION_RECONFIGURE ->
                serviceCommands.requestConnection(true)
            ACTION_SWITCH_SERVER -> if (intent?.getBooleanExtra(EXTRA_HOT_SWITCH, false) != true &&
                intent?.getBooleanExtra(EXTRA_FORCE_RECONNECT, false) != true) serviceCommands.requestConnection(true)
        }
        if (action == ACTION_SWITCH_SERVER || action == ACTION_RECONFIGURE || action == ACTION_PAUSE) {
            VpnStateStore.invalidateMeasurements(coreOwner)
            networkChanges.reset()
            handoverServer = null
        }
        AppLogger.d(LOG_TAG, "onStartCommand action: $action")
        when (action) {
            ACTION_DISCONNECT -> {
                networkChanges.reset()
                handoverServer = null
                clearSharing()
                retireHotSwitch()
                val endBy = EndBy.entries.firstOrNull { it.wire == intent?.getStringExtra(EXTRA_END_BY) }
                val finalEndBy = endBy ?: EndBy.USER
                val finalEndCode = if (endBy == null) "user" else intent?.getStringExtra(EXTRA_END_CODE)?.let(::safeTelemetryCode)
                val finalTsubasaEngine = currentEngine?.takeIf {
                    !serviceCommands.isStopping &&
                        it.kind == TunnelEngineKind.LEVIK_TSUBASA &&
                        coreRunning &&
                        telemetry.active
                }
                val finalTsubasaPrepared = currentPreparedSession.takeIf { finalTsubasaEngine != null }
                if (finalTsubasaEngine == null && !serviceCommands.isStopping) {
                    telemetry.finish(finalEndBy, finalEndCode)
                }
                automaticRollbackServerId = null
                automaticTargetServerId = null
                pendingAutoFallback = null
                pendingRegularNetwork = null
                tunnelHealthPolicy.reset()
                smartLadder.reset()
                allowlistLadder.reset()
                allowlistOverride = false
                pauseJob?.cancel()
                pauseJob = null
                connectionJob?.cancel()
                connectionJob = null
                // OFF wins over a reconnect in flight: it holds the connection lock the stop waits
                // for, and the probes and checks below would otherwise start another attempt.
                reconnectJob?.cancel()
                mobileAutomationJob?.cancel()
                autoHealingJob?.cancel()
                trafficCheckJob?.cancel()
                smartAutoLiveRuntime?.close()
                smartAutoLiveRuntime = null
                serviceRouteRuntime?.close()
                serviceRouteRuntime = null
                VpnStateStore.update(coreOwner) { it.copy(state = VpnConnectionState.STOPPING, failure = null) }
                cancelPauseResumeAlarm()
                container.settings.setPausedUntilMs(0L)
                serviceCommands.enqueueStop(STOP_STUCK_AFTER_MS, ::abandonStuckStop) {
                    if (finalTsubasaEngine != null && telemetry.active) {
                        try {
                            withTimeoutOrNull(FINAL_TSUBASA_SAMPLE_TIMEOUT_MS) {
                                recordTsubasaTelemetry(finalTsubasaEngine, finalTsubasaPrepared)
                            }
                        } finally {
                            telemetry.finish(finalEndBy, finalEndCode)
                        }
                    }
                    stopConnection(stopService = true, stopStartId = startId)
                }
            }
            ACTION_PAUSE -> {
                connectionJob?.cancel()
                reconnectJob?.cancel()
                val minutes = intent?.getIntExtra(EXTRA_PAUSE_MINUTES, 15) ?: 15
                val home = intent?.getStringExtra(EXTRA_PAUSE_HOME)?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_HOME_NAME }
                serviceScope.launch {
                    pauseConnection(minutes, home)
                }
            }
            ACTION_RESUME -> {
                serviceScope.launch {
                    resumeConnection()
                }
            }
            ACTION_RECONNECT -> scheduleReconnect(AttemptCause.RECONNECT)
            ACTION_AUTOMATIC_SELECTION -> requestAutomaticSelection()
            ACTION_RECONFIGURE, ACTION_SWITCH_SERVER -> {
                val requestedServer = intent?.getStringExtra(EXTRA_SERVER_ID)
                if (requestedServer != null && container.repository.tunnelProfile.value?.servers
                        ?.firstOrNull { it.id == requestedServer }?.let(::protocolDisabled) == true
                ) return START_STICKY
                val forceReconnect = intent?.getBooleanExtra(EXTRA_FORCE_RECONNECT, false) == true
                val forceProfile = if (forceReconnect) container.repository.tunnelProfile.value else null
                if (forceReconnect &&
                    (!coreRunning || serviceCommands.isStopping || serviceCommands.connectionGeneration == null ||
                        !hotSwitchReconnectTargetExists(forceProfile, currentSubscriptionId, requestedServer))) {
                    VpnStateStore.update(coreOwner) { state ->
                        if (state.state == VpnConnectionState.CONNECTED && requestedServer != null)
                            state.copy(hotSwitch = HotSwitchSnapshot(HotSwitchPhase.FAILED, requestedServer), hotSwitchServerIds = availableHotSwitchIds())
                        else state
                    }
                    return START_STICKY
                }
                val required = if (forceReconnect) RequiredConnectionTarget(requireNotNull(forceProfile).subscriptionId, requireNotNull(requestedServer)) else null
                if (forceReconnect) container.settings.setAutomaticServer(false)
                if (action == ACTION_SWITCH_SERVER && intent?.getBooleanExtra(EXTRA_HOT_SWITCH, false) == true &&
                    !intent.getBooleanExtra(EXTRA_FORCE_RECONNECT, false)) {
                    if (requestedServer != null) requestManualHotSwitch(requestedServer)
                    return START_STICKY
                }
                retireHotSwitch()
                smartAutoLiveRuntime?.close()
                smartAutoLiveRuntime = null
                serviceRouteRuntime?.close()
                serviceRouteRuntime = null
                if (pauseJob != null) telemetry.record { it.unpause() }
                val deferTelemetry = serviceCommands.isStopping
                if (!deferTelemetry) beginOrContinueTelemetry(SessionTrigger.USER, AttemptCause.SERVER_SWITCH)
                pauseJob?.cancel()
                pauseJob = null
                cancelPauseResumeAlarm()
                container.settings.setPausedUntilMs(0L)
                val newServerId = intent?.getStringExtra(EXTRA_SERVER_ID)
                if (newServerId != null) {
                    automaticRollbackServerId = null
                    automaticTargetServerId = null
                    pendingAutoFallback = null
                    tunnelHealthPolicy.reset()
                    smartLadder.reset()
                    allowlistLadder.reset()
                    // A regular server picked by hand under allowlists is the user's to keep.
                    allowlistOverride = !container.settings.automaticServer.value &&
                        lastWhitelistMode == WhitelistMode.ACTIVE &&
                        runCatching { readPreparedProfile() }.getOrNull()?.servers
                            ?.firstOrNull { it.id == newServerId }?.isMobileServer() == false
                    container.secureStore.put(SecureFileStore.SELECTED_SERVER, newServerId.encodeToByteArray())
                }
                connectionJob?.cancel()
                connectionJob = serviceScope.launch {
                    stopConnection(stopService = false)
                    connect(
                        required = required,
                        userSelected = action == ACTION_SWITCH_SERVER && newServerId != null,
                        onStartTelemetry = if (deferTelemetry) {
                            { beginOrContinueTelemetry(SessionTrigger.USER, AttemptCause.SERVER_SWITCH) }
                        } else null,
                    )
                }
            }
            else -> {
                val wasPaused = pauseJob != null
                pauseJob?.cancel()
                pauseJob = null
                cancelPauseResumeAlarm()
                container.settings.setPausedUntilMs(0L)
                if (coreRunning && !lockdownActive && !serviceCommands.isStopping) {
                    VpnStateStore.update(coreOwner) {
                        it.copy(
                            state = VpnConnectionState.CONNECTED,
                            engine = currentServer?.engine,
                            serverId = currentServer?.id,
                            serverName = currentServerName,
                            serverCountryCode = currentServer?.countryCode,
                            effectiveRoutingProfile = currentServer?.effectiveRoutingProfile(container.settings.routingPreset.value)
                                ?: EffectiveRoutingProfile.USER_SELECTED,
                            failure = null,
                        )
                    }
                    showForeground(VpnConnectionState.CONNECTED, currentServerName)
                    return START_STICKY
                }
                if (connectionJob?.isActive == true) {
                    showForeground(VpnConnectionState.CONNECTING, null)
                    return START_STICKY
                }
                smartLadder.reset()
                val trigger = sessionTrigger(intent)
                val deferTelemetry = serviceCommands.isStopping && !(wasPaused && telemetry.active)
                if (wasPaused && telemetry.active) {
                    telemetry.record { it.unpause() }
                    nextAttemptCause = AttemptCause.RESUME
                } else if (!deferTelemetry) {
                    beginOrContinueTelemetry(trigger, AttemptCause.RECONNECT)
                }
                showForeground(VpnConnectionState.CONNECTING, null)
                connectionJob = serviceScope.launch {
                    connect(
                        userSelected = trigger == SessionTrigger.USER,
                        onStartTelemetry = if (deferTelemetry) {
                            { beginOrContinueTelemetry(trigger, AttemptCause.RECONNECT) }
                        } else null,
                    )
                }
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        retireHotSwitch()
        serviceCommands.requestConnection(false)
        networkChanges.reset()
        handoverServer = null
        connectionJob?.cancel()
        reconnectJob?.cancel()
        AppLogger.w(LOG_TAG, "VPN permission revoked by system/user")
        telemetry.finish(EndBy.SYSTEM, "permission_revoked")
        VpnStateStore.set(
            coreOwner,
            VpnSnapshot(
                state = VpnConnectionState.ERROR,
                failure = VpnFailure.PERMISSION_REVOKED,
            ),
        )
        serviceScope.launch {
            stopConnection(stopService = true, preserveError = true)
        }
        super.onRevoke()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (coreRunning) {
            showForeground(VpnConnectionState.CONNECTED, currentServerName)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        clearSharing()
        retireHotSwitch()
        serviceCommands.requestConnection(false)
        networkChanges.reset()
        handoverServer = null
        runCatching { handoverTun.getAndSet(null)?.close() }
        container.appPlatform.smartAuto.liveSessionStopped(coreOwner)
        smartAutoLiveRuntime?.close()
        smartAutoLiveRuntime = null
        container.appPlatform.smartAuto.liveSessionStopped(coreOwner)
        smartAutoLiveConfig?.close()
        smartAutoLiveConfig = null
        privateTrafficProbe?.close()
        privateTrafficProbe = null
        serviceRouteRuntime?.close()
        serviceRouteRuntime = null
        serviceRouteReporter = null
        serviceRouteConfig?.close()
        serviceRouteConfig = null
        container.repository.serviceRoutesStopped()
        AppLogger.i(LOG_TAG, "LevikVpnService onDestroy")
        telemetry.finish(EndBy.SYSTEM, null)
        runCatching { unregisterReceiver(pauseResumeReceiver) }
        cancelPauseResumeAlarm()
        releaseAllWakeLocks()
        ServerPinger.unregisterSocketProtector(coreOwner)
        runCatching { container.trafficHistoryStore.flushAsync() }
        val cleanup = lifecycleGate.withLock {
            destroyed.set(true)
            lockdownActive = false
            pendingAutoFallback = null
            tunnelHealthPolicy.reset()
            pauseJob?.cancel()
            pauseJob = null
            connectionJob?.cancel()
            reconnectJob?.cancel()
            statsJob?.cancel()
            profileExpiryJob?.cancel()
            autoHealingJob?.cancel()
            yandexRefreshJob?.cancel()
            yandexRefreshJob = null
            relayEntitlementWatchdogJob?.cancel()
            mobileAutomationJob?.cancel()
            deviceWakeObserverJob?.cancel()
            deviceWakeObserverJob = null
            networkMonitor.stop(releaseCellular = false)
            underlyingNetwork.set(null)
            detachNativeLocked()
        }
        serviceScope.cancel()
        container.nativeCleanupScope.launch {
            try {
                releaseNative(cleanup)
                retireIdleEngineProcesses()
            } finally {
                container.tunnelEngineRegistry.retireOwner(coreOwner)
            }
        }
        VpnStateStore.release(coreOwner, preserveTerminalError = true)
        super.onDestroy()
    }

    /** Takes the core, the TUN and the probes away from the service. Call with [lifecycleGate] held. */
    private fun detachNativeLocked(): NativeCleanup {
        val capturedLease = coreLease
        val capturedEngine = currentEngine
        val capturedPrepared = currentPreparedSession
        val capturedTun = tunInterface
        val capturedProbes = smartAutoNativeProbes
        smartAutoNativeProbes = emptyList()
        coreRunning = false
        coreBoundNetwork = null
        coreLease = null
        tunInterface = null
        currentEngineRequest = null
        currentPreparedSession = null
        currentEngineAttempt = null
        currentEngine = null
        currentServer = null
        connectingServer = null
        currentSubscriptionId = null
        currentServerName = null
        currentNetwork = null
        currentBootstrapDnsServer = null
        currentNetworkHealthy = true
        validationLossCheckedNetwork = null
        lastValidationLossWakeAtMs = 0L
        return NativeCleanup(capturedEngine, capturedPrepared, capturedLease, capturedTun, capturedProbes)
    }

    private fun releaseNative(cleanup: NativeCleanup) {
        try {
            runCatching {
                cleanup.engine?.stop(coreOwner, cleanup.prepared, cleanup.lease)
            }
        } finally {
            cleanup.probes.forEach { runCatching { it.close() } }
            runCatching { cleanup.tunInterface?.close() }
            networkMonitor.releaseCellularNetwork()
        }
    }

    /**
     * OFF must always remove the system VPN. A connection or probe blocked in a call that
     * ignores cancellation keeps [connectionMutex], so the ordinary stop never starts. Release
     * the core and the TUN without that lock, as [onDestroy] does, and let the service go.
     */
    private fun abandonStuckStop() {
        if (!serviceCommands.isStopping || !stopAbandoned.compareAndSet(false, true)) return
        AppLogger.w(LOG_TAG, "VPN stop is stuck; releasing the tunnel without the connection lock")
        val released = Job()
        container.nativeCleanupScope.launch {
            // A native stop that never returns keeps a TUN descriptor, and the system VPN, open.
            // Ending the process is then the only way to honour OFF.
            if (withTimeoutOrNull(STUCK_STOP_RELEASE_MS) { released.join() } == null) {
                AppLogger.e(LOG_TAG, "Releasing a stuck VPN stop failed; ending the process")
                Process.killProcess(Process.myPid())
            }
        }
        container.nativeCleanupScope.launch {
            try {
                val cleanup = lifecycleGate.withLock {
                    lockdownActive = false
                    detachNativeLocked()
                }
                releaseNative(cleanup)
            } finally {
                released.complete()
            }
            withContext(Dispatchers.Main) {
                VpnStateStore.set(coreOwner, VpnSnapshot())
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private var lastExternalServerId: String? = null

    private fun protocolDisabled(server: TunnelServer): Boolean {
        val candidateNetwork = currentNetwork?.takeIf {
            server.networkRequirement != TunnelNetworkRequirement.CELLULAR_ALLOWLIST || networkMonitor.isCellular(it)
        } ?: networkMonitor.activeNetwork(server.networkRequirement)
        return container.appPlatform.isProtocolDisabled(server, candidateNetwork)
    }

    private suspend fun checkExternalServers(
        profile: PreparedTunnelProfile,
        network: Network,
        generation: Long,
        dns: String?,
        fragmentSniHosts: Set<String>,
    ): TunnelServer {
        require(profile.externalPoolAllowed) { getString(R.string.external_pool_subscription_required) }
        val servers = profile.externalPool?.validated { getString(R.string.external_pool_route, it) }?.servers.orEmpty()
            .filterNot { container.appPlatform.isProtocolDisabled(it, network) }
            .sortedBy { it.id != lastExternalServerId }
        require(servers.isNotEmpty()) { getString(R.string.external_pool_no_cached_servers) }
        val checked = mutableSetOf<String>()
        fun progress() { VpnStateStore.update(coreOwner) { it.copy(externalPoolProgress = ExternalPoolProgress(checked.size, servers.size)) } }
        progress()
        suspend fun probe(batch: List<TunnelServer>): TunnelServer? {
            coroutineContext.ensureActive()
            check(serviceCommands.permitsConnection(generation)) { "Connection was superseded" }
            SmartRouteProbeConfig(batch, filesDir).use { config ->
                // The same transport transforms as the final core, stripped of its TUN and listeners below.
                val base = container.json.parseToJsonElement(XrayConfigBuilder(container.json, geminiAppRouting = geminiAppRouting(this@LevikVpnService)).build(
                    profile = profile.copy(servers = batch, serviceRoutes = null, serviceRouteOwner = null),
                    selectedServerId = batch.first().id, tunFileDescriptor = 0,
                    antiDpiEnabled = container.settings.antiDpiEnabled.value,
                    antiDpiPackets = container.settings.antiDpiPackets.value,
                    antiDpiLength = container.settings.antiDpiLength.value,
                    antiDpiInterval = container.settings.antiDpiInterval.value,
                    xhttpMuxHosts = container.appPlatform.xhttpMuxHosts(),
                    fragmentSniHosts = fragmentSniHosts,
                )).jsonObject
                val protector = fileDescriptorProtector(network, batch.first())
                val controller = object : libXray.DialerController {
                    override fun protectFd(fd: Long): Boolean = protector.protectAndBind(fd)
                }
                val lease = lifecycleGate.withLock {
                    check(!destroyed.get() && serviceCommands.permitsConnection(generation)) { "Connection was superseded" }
                    container.xrayRuntime.start(coreOwner, container.json.encodeToString(JsonObject.serializer(), config.apply(base)),
                        controller, dns, replaceActive = false,
                        listenerController = object : libXray.DialerController {
                            override fun protectFd(fd: Long): Boolean = protectUnboundTunnelSocket(fd, ::protect)
                        })
                }
                try {
                    SmartRouteProber(config.candidates, requestTimeoutMs = 12_000L).use { prober ->
                        return firstVerifiedExternalServer(batch,
                            verify = { server -> withTimeoutOrNull(12_000L) { prober.verifyExternalData(server.id) } == true },
                            onChecked = { server -> checked.add(server.id); progress() })
                    }
                } finally { container.xrayRuntime.stop(coreOwner, lease) }
            }
        }
        try {
            for (batch in servers.chunked(4)) {
                coroutineContext.ensureActive()
                val winner = try { probe(batch) }
                catch (error: CancellationException) { throw error }
                catch (_: Exception) {
                    // One unsupported source must not invalidate its three otherwise valid neighbours.
                    var result: TunnelServer? = null
                    for (server in batch) {
                        result = try { probe(listOf(server)) } catch (error: CancellationException) { throw error }
                            catch (_: Exception) { checked.add(server.id); progress(); null }
                        if (result != null) break
                    }
                    result
                }
                if (winner != null) { lastExternalServerId = winner.id; return winner }
            }
            error(getString(R.string.external_pool_no_working_servers))
        } finally { VpnStateStore.update(coreOwner) { it.copy(externalPoolProgress = null) } }
    }

    private suspend fun connect(
        required: RequiredConnectionTarget? = null,
        userSelected: Boolean = false,
        onStartTelemetry: (() -> Unit)? = null,
    ) {
        // A quick OFF/ON must wait for the old core and TUN to finish closing. The stop job
        // belongs to the service, so cancelling this connection cannot cancel that cleanup.
        serviceCommands.awaitPendingStop()
        coroutineContext.ensureActive()
        if (serviceCommands.connectionGeneration == null) return
        onStartTelemetry?.invoke()
        connectAfterStop(required, userSelected)
    }

    private suspend fun connectAfterStop(required: RequiredConnectionTarget?, userSelected: Boolean): Unit = connectionMutex.withLock connection@{
        if (sharingGuest != null) return@connection
        coroutineContext.ensureActive()
        val generation = serviceCommands.connectionGeneration ?: return@connection
        if (destroyed.get()) return@connection
        val fallbackAttempt = pendingAutoFallback
        val manualConnection = userSelected && !container.settings.automaticServer.value
        var attemptedServerId: String? = null
        if (lockdownActive) {
            // A fresh connect attempt always replaces the Kill Switch lockdown TUN.
            lockdownActive = false
            stopCoreAndTun()
        }
        if (coreRunning) return@connection
        acquireTransitionWakeLock()
        try {
        val attemptCause = if (fallbackAttempt != null) AttemptCause.FAILOVER else nextAttemptCause
        nextAttemptCause = AttemptCause.RECONNECT
        val progress = AttemptProgress(AttemptStage.PROFILE, "profile_missing")
        val startingState = if (handoverTun.get() != null) VpnConnectionState.RECONNECTING else VpnConnectionState.CONNECTING
        VpnStateStore.set(coreOwner, VpnSnapshot(state = startingState))
        showForeground(startingState, null)

        try {
            checkDisclosureConsent()
            var profile = container.repository.cachedTunnel() ?: error("Encrypted tunnel profile is unavailable")
            val selectedId = required?.serverId ?: fallbackAttempt?.targetServerId ?: readSelectedServerId()
            attemptedServerId = selectedId
            val cachedSelected = profile.servers.firstOrNull { it.id == selectedId }
            if (cachedSelected != null && protocolDisabled(cachedSelected) &&
                (required != null || fallbackAttempt != null || !container.settings.automaticServer.value)
            ) throw ApiException.Rejected("protocol_disabled", false, 503)
            if (cachedSelected?.engine == TunnelEngineKind.LEVIK_RELAY && !protocolDisabled(cachedSelected) &&
                !container.repository.admitsCachedRelay(profile)
            ) {
                progress.reach(AttemptStage.PROFILE, "relay_access_refresh")
                profile = container.repository.prepareRelayConnection(profile.subscriptionId)
                require(profile.servers.any { it.id == selectedId && it.engine == TunnelEngineKind.LEVIK_RELAY }) {
                    "Selected relay server is unavailable"
                }
            }
            progress.reach(AttemptStage.PROFILE, "subscription_expired")
            profile.subscriptionExpiresAt?.let { value ->
                require(Instant.parse(value).isAfter(Instant.now())) {
                    "Subscription has expired"
                }
            }
            progress.reach(AttemptStage.PROFILE, "config_invalid")
            if (required != null) require(hotSwitchReconnectTargetExists(profile, required.subscriptionId, required.serverId)) {
                "Selected HotSwitch server is no longer available"
            }
            val allowedServers = profile.servers.filterNot(::protocolDisabled)
            if (allowedServers.isEmpty() && profile.servers.isNotEmpty()) throw ApiException.Rejected("protocol_disabled", false, 503)
            if (allowedServers.size != profile.servers.size) profile = profile.copy(servers = allowedServers)
            var selected = if (fallbackAttempt != null || required != null) {
                profile.servers.firstOrNull { it.id == selectedId }
                    ?: error("Auto-failover server is no longer present in the tunnel profile")
            } else {
                profile.servers.firstOrNull { it.id == selectedId }
                    ?: profile.servers.firstOrNull(TunnelServer::isEligibleForAutomaticSelection)
                    // Levik Game alone has no ordinary servers: Game is the subscription's only server.
                    ?: profile.servers.singleOrNull { it.engine == TunnelEngineKind.LEVIK_GAME }
                    ?: error("Tunnel profile has no server eligible for automatic selection")
            }
            if (sharingHost != null && (selected.engine != TunnelEngineKind.XRAY ||
                    SystemClock.elapsedRealtime() >= sharingHostDeadlineMs ||
                    sharingHost?.invitation?.host !in SharingNetworks.localAddresses())) {
                sharingHost = null
                SharingStateStore.update { it.copy(host = null, busy = false,
                    error = getString(R.string.sharing_host_mode_ended)) }
            }
            progress.reach(AttemptStage.PROFILE, "profile_expired")
            val yandexExpiry = selected.yandexConfig?.let {
                Instant.ofEpochSecond(it.expiresAt).toString()
            }
            val tsubasaExpiry = selected.tsubasaConfig?.let { cfg ->
                val validUntil = runCatching { Instant.parse(cfg.validUntil) }.getOrNull()
                    ?: throw TunnelEngineFailureException("tsubasa_credential_expired")
                val latestEndpoint = cfg.endpoints
                    .mapNotNull { runCatching { Instant.parse(it.expiresAt) }.getOrNull() }
                    .maxOrNull()
                    ?: throw TunnelEngineFailureException("tsubasa_credential_expired")
                minOf(validUntil, latestEndpoint).toString()
            }
            val connectionExpiresAt = (yandexExpiry ?: selected.relayConfig?.bootstrap?.expiresAt ?: tsubasaExpiry)
                ?.also { value ->
                    if (!Instant.parse(value).isAfter(Instant.now())) {
                        if (selected.engine == TunnelEngineKind.LEVIK_TSUBASA) {
                            throw TunnelEngineFailureException("tsubasa_credential_expired")
                        }
                        throw IllegalArgumentException("Relay credential has expired")
                    }
                }
                ?.let { credentialExpiry ->
                    listOfNotNull(profile.subscriptionExpiresAt, credentialExpiry)
                        .minBy { Instant.parse(it) }
                }
                ?: profile.subscriptionExpiresAt
            val connectionExpiryDeadline = connectionExpiresAt?.let { value ->
                MonotonicCredentialDeadline.create(
                    expiresAt = Instant.parse(value),
                    wallClockNow = Instant.now(),
                    elapsedRealtimeMs = SystemClock.elapsedRealtime(),
                )
            }

            connectingServer = selected
            handoverServer = selected
            var selectedName = selected.localizedName(resources)
            AppLogger.i(LOG_TAG, "Establishing VPN connection")

            progress.reach(AttemptStage.TUN, "unreachable")
            val network = networkMonitor.acquireNetwork(selected.networkRequirement)
                ?: if (selected.networkRequirement == TunnelNetworkRequirement.CELLULAR_ALLOWLIST) {
                    throw TunnelNetworkRequirementException(
                        TunnelNetworkRequirementViolation.CELLULAR_NETWORK_REQUIRED,
                    )
                } else {
                    throw NetworkSetupException("No usable underlying network")
                }
            currentNetwork = network
            container.whitelistDetector.onNetworkChanged(network)
            currentNetworkHealthy = true
            validationLossCheckedNetwork = null
            lastValidationLossWakeAtMs = 0L
            if (container.appPlatform.isProtocolDisabled(selected, network)) throw ApiException.Rejected("protocol_disabled", false, 503)
            enforceNetworkRequirement(selected, network)
            underlyingNetwork.set(network)
            prepareTelemetryNetwork(network)
            var bootstrapDnsServer = resolveBootstrapDnsServer(selected, network)
            currentBootstrapDnsServer = bootstrapDnsServer
            val fragmentSniHosts = container.appPlatform.transportSniPolicy().fragmentSniHosts
            if (selected.id == EXTERNAL_AUTO_ID) {
                selected = checkExternalServers(profile, network, generation, bootstrapDnsServer, fragmentSniHosts)
                // Only the chosen route enters the long-lived core; the catalog stays in the encrypted cache.
                profile = profile.copy(servers = listOf(selected), serviceRoutes = null, serviceRouteOwner = null)
                connectingServer = selected
                handoverServer = selected
                selectedName = selected.localizedName(resources)
            }
            // Keep observing physical changes during startup, not only after the core is ready.
            lifecycleGate.withLock {
                check(!destroyed.get()) { "VPN service was destroyed during startup" }
                networkMonitor.start()
            }
            progress.reach(AttemptStage.CORE, "config_invalid")
            val dnsProvider = container.settings.dnsProvider.value
            val primaryDns = if (dnsProvider == DnsProvider.CUSTOM) {
                // Older versions accepted IPv6 literals in the custom IPv4 field.
                container.settings.customDnsIpv4.value.trim()
                    .takeUnless { it.isEmpty() || ':' in it }
                    ?: dnsProvider.primaryIpv4
            } else {
                dnsProvider.primaryIpv4
            }
            val secondaryDns = if (dnsProvider == DnsProvider.CUSTOM) "8.8.8.8" else dnsProvider.secondaryIpv4

            val routingPreset = container.settings.routingPreset.value
            val routingProfile = selected.effectiveRoutingProfile(routingPreset)
            // Keep all lists from one verified snapshot when building the native request.
            val signedRouting = container.signedRoutingCatalog.current()
            val antiDpi = container.settings.antiDpiEnabled.value
            val useDoh = container.settings.useDoh.value
            val dohUrl = if (useDoh) {
                if (dnsProvider == DnsProvider.CUSTOM) {
                    container.settings.customDohUrl.value.ifBlank { null }
                } else {
                    dnsProvider.dohUrl
                }
            } else null

            // Smart Auto connects at once to the ranked choice (cached full-route measurements first)
            // and measures every route afterwards through the running core, see SmartAutoLiveRuntime.
            // Load endpoint-specific routing only after the actual complete route has been chosen.
            if (!selected.id.startsWith("external:")) {
                profile = container.repository.prepareCachedServiceRoutes(profile, selected, container.appPlatform.flagEnabled("service_routes"))
            }
            if (selected.engine == TunnelEngineKind.LEVIK_TSUBASA &&
                container.repository.serviceRouteState.value == "unsupported" &&
                container.repository.serviceRouteDetail.value == "tsubasa_not_supported"
            ) {
                throw TunnelEngineFailureException("tsubasa_service_routes_unsupported")
            }
            val routes = ServiceRouteConfig.prepare(profile, selected, filesDir, container.settings.autoFallbackServer.value)
            serviceRouteConfig = routes
            telemetry.record { it.attempt(selected.name, selected.telemetryProtocol(), attemptCause) }

            var liveProfile = profile
            // Keep Tsubasa in its own isolated CoreHostService process instead of spawning parallel Go probe instances.
            val liveOriginals = if (sharingHost == null && selected.engine != TunnelEngineKind.LEVIK_TSUBASA &&
                selected.isSmartAutoCandidate() &&
                (selected.engine == TunnelEngineKind.XRAY || container.settings.automaticServer.value))
                SmartRouteSelection.candidates(listOf(selected) + profile.servers.filter { it.id != selected.id &&
                    it.engine != TunnelEngineKind.LEVIK_TSUBASA && it.isSmartAutoCandidate() &&
                    (it.engine == TunnelEngineKind.XRAY || container.settings.automaticServer.value) && !container.appPlatform.underMaintenance(it) })
            else emptyList()
            if (liveOriginals.isNotEmpty()) {
                val converted = mutableListOf<TunnelServer>()
                val lowRam = getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice == true
                withTimeoutOrNull(4_000L) {
                    for (candidate in liveOriginals.filter { it.engine == TunnelEngineKind.LEVIK_TUIC }.take(if (lowRam) 1 else 2)) {
                        val prepared = try { container.tunnelEngineRegistry.require(candidate.engine).prepareRouteProbe(candidate, TunnelEngineEnvironment(
                            network = network, protector = fileDescriptorProtector(network, candidate), dnsServer = bootstrapDnsServer,
                            unboundSocketProtector = { fd -> protectUnboundTunnelSocket(fd, ::protect) },
                        )) } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
                        if (prepared != null) {
                            val accepted = lifecycleGate.withLock {
                                if (destroyed.get() || !serviceCommands.permitsConnection(generation)) false
                                else { smartAutoNativeProbes = smartAutoNativeProbes + prepared; true }
                            }
                            if (!accepted) { prepared.close(); throw CancellationException("Connection was superseded during probe setup") }
                            converted += XrayConfigBuilder(container.json, geminiAppRouting = geminiAppRouting(this@LevikVpnService)).withTuicProxy(profile, candidate.id, prepared.proxy).servers.first()
                        }
                    }
                }
                val coreServers = profile.servers.filter { it.engine == TunnelEngineKind.XRAY } + converted
                val pool = liveOriginals.filter { source -> coreServers.any { it.id == source.id } }
                if (pool.any { it.id == selected.id }) {
                    liveProfile = profile.copy(servers = coreServers)
                    val liveBootstrapDns = bootstrapDnsServer ?: networkMonitor.awaitBootstrapDnsServer(network)
                    bootstrapDnsServer = liveBootstrapDns
                    currentBootstrapDnsServer = liveBootstrapDns
                    smartAutoLiveConfig = SmartAutoLiveConfig(pool.map { source -> coreServers.first { it.id == source.id } }, selected.id, filesDir, routes, pool)
                    hotSwitchProfile = profile
                    hotSwitchContexts = pool.associate {
                        it.id to container.appPlatform.smartAuto.measurementContext(it, fragmentSniHosts, antiDpi)
                    }
                } else {
                    smartAutoNativeProbes.forEach { runCatching { it.close() } }
                    smartAutoNativeProbes = emptyList()
                }
            }
            val live = smartAutoLiveConfig
            if (live == null) {
                if (!usesPhysicalBootstrapDns(selected.engine, smartAutoLive = false)) {
                    // Keep currentBootstrapDnsServer aligned with !coreRunning until startup commits
                    // coreRunning=true atomically under synchronized(this@LevikVpnService).
                    bootstrapDnsServer = null
                }
                hotSwitchContexts = mapOf(selected.id to
                    container.appPlatform.smartAuto.measurementContext(selected, fragmentSniHosts, antiDpi))
            }
            val gamePackages = gamePackagesFor(selected)
            // Smart Auto already owns private per-exit sockets. Only a standalone
            // Anti-Block tunnel needs its own path for the connectivity check.
            if (live == null && routingPreset == RoutingPreset.BLOCKED_ONLY && gamePackages == null) {
                privateTrafficProbe = SmartRouteProbeConfig(listOf(selected), filesDir)
            }
            val configBuilder = XrayConfigBuilder(
                container.json,
                geminiAppRouting = geminiAppRouting(this@LevikVpnService),
                appAdBlock = appAdBlockRouting(profile, gamePackages),
                trafficProbe = privateTrafficProbe?.candidates?.single(),
            )

            // Regular servers and the TUIC sidecar share one Xray configuration path.
            fun regularXrayConfig(
                buildProfile: PreparedTunnelProfile,
                tunFileDescriptor: Int,
                antiDpiEnabled: Boolean,
            ): String {
                val base = configBuilder.build(
                profile = buildProfile,
                selectedServerId = selected.id,
                tunFileDescriptor = tunFileDescriptor,
                routingPreset = routingPreset,
                bypassRussianTraffic = container.settings.bypassRussianTraffic.value,
                russianDirectCidrs = signedRouting?.russianCidrs ?: container.russianRoutingData.cidrs,
                primaryDnsIp = primaryDns,
                secondaryDnsIp = secondaryDns,
                dohEndpoint = dohUrl,
                antiDpiEnabled = antiDpiEnabled,
                antiDpiPackets = container.settings.antiDpiPackets.value,
                antiDpiLength = container.settings.antiDpiLength.value,
                antiDpiInterval = container.settings.antiDpiInterval.value,
                customDirectDomains = container.settings.customDirectDomains.value,
                customProxyDomains = container.settings.customProxyDomains.value,
                effectiveRoutingProfile = routingProfile,
                lteDirectCidrs = if (routingProfile == EffectiveRoutingProfile.LTE) {
                    signedRouting?.lteIpv4 ?: container.lteRoutingData.cidrs
                } else {
                    emptyList()
                },
                lteDirectDomains = if (routingProfile == EffectiveRoutingProfile.LTE) {
                    signedRouting?.lteDomains ?: container.lteRoutingData.domains
                } else {
                    emptyList()
                },
                xhttpMuxHosts = container.appPlatform.xhttpMuxHosts(),
                serviceRouteSession = routes,
                fragmentSniHosts = if (selected.engine == TunnelEngineKind.XRAY || live != null) fragmentSniHosts else emptySet(),
            )
                val routed = if (live == null) base else container.json.encodeToString(JsonObject.serializer(), live.apply(container.json.parseToJsonElement(base).jsonObject))
                return sharingHost?.let { host ->
                    require(selected.engine == TunnelEngineKind.XRAY) { getString(R.string.sharing_unsupported_mode) }
                    SharingConfig.host(routed, host, selected.tag, container.json)
                } ?: routed
            }

            val request = if (live != null) TunnelEngineRequest.Xray(
                configFactory = XrayConfigFactory { fd -> regularXrayConfig(liveProfile, fd, antiDpi) },
                tunPlan = xrayTunPlan(primaryDns = primaryDns, secondaryDns = secondaryDns),
            ) else when (selected.engine) {
                TunnelEngineKind.XRAY -> TunnelEngineRequest.Xray(
                    configFactory = XrayConfigFactory { tunFileDescriptor ->
                        regularXrayConfig(profile, tunFileDescriptor, antiDpi)
                    },
                    tunPlan = xrayTunPlan(
                        primaryDns = primaryDns,
                        secondaryDns = secondaryDns,
                    ),
                )
                TunnelEngineKind.LEVIK_TUIC -> TunnelEngineRequest.Tuic(
                    config = requireNotNull(selected.tuicConfig) {
                        "TUIC server has no configuration"
                    },
                    configFactory = RelayXrayConfigFactory { tunFileDescriptor, proxy ->
                        // TLS fragmentation applies to TCP; the QUIC sidecar hop never uses it.
                        regularXrayConfig(
                            configBuilder.withTuicProxy(profile, selected.id, proxy),
                            tunFileDescriptor,
                            antiDpiEnabled = false,
                        )
                    },
                    tunPlan = xrayTunPlan(
                        primaryDns = primaryDns,
                        secondaryDns = secondaryDns,
                    ),
                )
                TunnelEngineKind.LEVIK_TRUSTTUNNEL -> TunnelEngineRequest.TrustTunnel(
                    config = requireNotNull(selected.trustTunnelConfig) { "TrustTunnel server has no configuration" },
                    configFactory = RelayXrayConfigFactory { fd, proxy ->
                        regularXrayConfig(
                            configBuilder.withSocksProxy(profile, selected.id, selected.engine, proxy),
                            fd,
                            antiDpiEnabled = false,
                        )
                    },
                    tunPlan = xrayTunPlan(primaryDns = primaryDns, secondaryDns = secondaryDns),
                )
                TunnelEngineKind.LEVIK_TSUBASA -> TunnelEngineRequest.Tsubasa(
                    config = requireNotNull(selected.tsubasaConfig) { "Tsubasa server has no configuration" },
                    configFactory = RelayXrayConfigFactory { fd, proxy ->
                        // TCP TLS fragmentation does not apply to Tsubasa's UDP transport or loopback SOCKS5 hop.
                        regularXrayConfig(
                            configBuilder.withTsubasaProxy(profile, selected.id, proxy),
                            fd,
                            antiDpiEnabled = false,
                        )
                    },
                    tunPlan = xrayTunPlan(primaryDns = primaryDns, secondaryDns = secondaryDns),
                )
                TunnelEngineKind.LEVIK_GAME -> {
                    val gameConfig = requireNotNull(selected.gameConfig) {
                        "Levik Game server has no configuration"
                    }
                    // The game's sign-in, shop and chat (TCP, DNS, QUIC) take the fastest ordinary
                    // server, so games that Russia blocks work; Levik Game alone keeps them direct.
                    val carrier = if (gameConfig.only) null else gameCarrier(profile, network)
                    GameStatusStore.setCarrier(carrier?.name)
                    AppLogger.i(LOG_TAG, "Levik Game: other game traffic ${if (carrier == null) "goes direct" else "takes ${carrier.smartProtocol()}"}")
                    TunnelEngineRequest.Game(
                    config = gameConfig,
                    preferredExitId = container.settings.gameExitId.value,
                    configFactory = GameXrayConfigFactory { tunFileDescriptor, endpoint ->
                        configBuilder.buildGame(
                            config = gameConfig,
                            tunFileDescriptor = tunFileDescriptor,
                            endpoint = endpoint,
                            primaryDnsIp = primaryDns,
                            secondaryDnsIp = secondaryDns,
                            carrier = carrier,
                            russianDirectCidrs = signedRouting?.russianCidrs ?: container.russianRoutingData.cidrs,
                            xhttpMuxHosts = container.appPlatform.xhttpMuxHosts(),
                        )
                    },
                    tunPlan = xrayTunPlan(
                        primaryDns = primaryDns,
                        secondaryDns = secondaryDns,
                        ipv6Enabled = true,
                    ),
                )
                }
                TunnelEngineKind.LEVIK_RELAY -> TunnelEngineRequest.Relay(
                    config = requireNotNull(selected.relayConfig) {
                        "Relay server has no bootstrap configuration"
                    },
                    allowInteractiveVkAuth = manualConnection,
                    configFactory = RelayXrayConfigFactory { tunFileDescriptor, proxy ->
                        configBuilder.buildRelayProxy(
                            profile = profile,
                            tunFileDescriptor = tunFileDescriptor,
                            proxy = proxy,
                            primaryDnsIp = primaryDns,
                            secondaryDnsIp = secondaryDns,
                            routingPreset = routingPreset,
                            customDirectDomains = container.settings.customDirectDomains.value,
                            customProxyDomains = container.settings.customProxyDomains.value,
                            lteDirectCidrs = if (routingPreset == RoutingPreset.BYPASS_RU) {
                                signedRouting?.lteIpv4 ?: container.lteRoutingData.cidrs
                            } else emptyList(),
                            lteDirectDomains = if (routingPreset == RoutingPreset.BYPASS_RU) {
                                signedRouting?.lteDomains ?: container.lteRoutingData.domains
                            } else emptyList(),
                        )
                    },
                    tunPlan = xrayTunPlan(
                        primaryDns = primaryDns,
                        secondaryDns = secondaryDns,
                    ),
                )
                TunnelEngineKind.LEVIK_YANDEX -> TunnelEngineRequest.Yandex(
                    config = requireNotNull(selected.yandexConfig) {
                        "Yandex server has no bootstrap configuration"
                    },
                    configFactory = RelayXrayConfigFactory { tunFileDescriptor, proxy ->
                        configBuilder.buildRelayProxy(
                            profile = profile,
                            resolveTargets = true,
                            tunFileDescriptor = tunFileDescriptor,
                            proxy = proxy,
                            primaryDnsIp = primaryDns,
                            secondaryDnsIp = secondaryDns,
                            routingPreset = routingPreset,
                            customDirectDomains = container.settings.customDirectDomains.value,
                            customProxyDomains = container.settings.customProxyDomains.value,
                            lteDirectCidrs = if (routingPreset == RoutingPreset.BYPASS_RU) {
                                signedRouting?.lteIpv4 ?: container.lteRoutingData.cidrs
                            } else emptyList(),
                            lteDirectDomains = if (routingPreset == RoutingPreset.BYPASS_RU) {
                                signedRouting?.lteDomains ?: container.lteRoutingData.domains
                            } else emptyList(),
                        )
                    },
                    tunPlan = xrayTunPlan(
                        primaryDns = primaryDns,
                        secondaryDns = secondaryDns,
                        ipv6Enabled = false,
                    ),
                )
            }
            val engine = container.tunnelEngineRegistry.require(if (request is TunnelEngineRequest.Xray) TunnelEngineKind.XRAY else selected.engine)
            val engineAttempt = Any()
            check(!destroyed.get()) { "VPN service was destroyed during startup" }
            progress.reach(startStage(selected), "core_start_failed")
            val prepared = engine.prepare(
                owner = coreOwner,
                request = request,
                environment = TunnelEngineEnvironment(
                    network = network,
                    protector = fileDescriptorProtector(network, selected),
                    tsubasaPath = turboPathFactory(network, selected, engineAttempt),
                    tsubasaTransport = tsubasaTransport(network, selected),
                    dnsServer = bootstrapDnsServer,
                    unboundSocketProtector = { fd -> protectUnboundTunnelSocket(fd, ::protect) },
                    terminalFailureHandler = { code -> onTunnelEngineTerminalFailure(code, engineAttempt) },
                    listenerSocketProtector = if (sharingHost != null) ({ fd -> protectUnboundTunnelSocket(fd, ::protect) }) else null,
                ),
            )
            val acceptedPrepared = lifecycleGate.withLock {
                if (destroyed.get() || !coroutineContext.isActive || !serviceCommands.permitsConnection(generation)) {
                    false
                } else {
                    currentEngineRequest = request
                    currentPreparedSession = prepared
                    currentEngineAttempt = engineAttempt
                    currentEngine = engine
                    currentServer = selected
                    currentSubscriptionId = profile.subscriptionId
                    currentServerName = selectedName
                    true
                }
            }
            if (!acceptedPrepared) {
                runCatching { engine.stop(coreOwner, prepared) }
                coroutineContext.ensureActive()
                return@connection
            }
            checkConnectionDeadline(connectionExpiryDeadline)
            progress.reach(AttemptStage.TUN, "tun_failed")
            val tun = try {
                establishTun(selectedName, prepared.tunPlan, gamePackages)
            } catch (error: SecurityException) {
                throw error
            } catch (error: RuntimeException) {
                throw NetworkSetupException("Unable to establish the Android VPN", error)
            }
            val acceptedTun = lifecycleGate.withLock {
                if (destroyed.get()) {
                    false
                } else {
                    tunInterface = tun
                    true
                }
            }
            if (!acceptedTun) {
                runCatching { tun.close() }
                return@connection
            }
            if (!setUnderlyingNetworks(arrayOf(network))) {
                throw NetworkSetupException(
                    "Unable to bind the VPN to its underlying network",
                )
            }
            progress.reach(startStage(selected), "core_start_failed")
            if (container.appPlatform.isProtocolDisabled(selected, network)) throw ApiException.Rejected("protocol_disabled", false, 503)
            coreLease = engine.start(
                owner = coreOwner,
                prepared = prepared,
                tun = AndroidTunnelFileDescriptorHandle(tun),
            )
            coroutineContext.ensureActive()
            checkConnectionDeadline(connectionExpiryDeadline)
            synchronized(this@LevikVpnService) {
                currentBootstrapDnsServer = bootstrapDnsServer
                coreBoundNetwork = network
                coreRunning = true
            }
            notifyCurrentEnginePowerState(engine, prepared, network)
            retireIdleEngineProcesses(except = engine.kind)
            sharingHost?.let { sharingTrafficControl = SharingTrafficControl(it.controlPath) }
            startHotSwitchOwner(network, generation)
            if (routes != null) {
                val (splitMode, splitPackages) = withAccountDirectApps(
                    container.settings.splitTunnelMode.value, container.settings.splitTunnelPackages.value,
                    if (BuildConfig.IS_PLAY_DISTRIBUTION) emptyList() else profile.directApps,
                )
                val exclusions = splitMode == SplitTunnelMode.ALLOWED && splitPackages.isNotEmpty() ||
                    splitMode == SplitTunnelMode.DISALLOWED && splitPackages.any { pkg ->
                        pkg != packageName && try { packageManager.getApplicationInfo(pkg, 0); true }
                        catch (_: PackageManager.NameNotFoundException) { false }
                    }
                serviceRouteReporter = { report ->
                    container.repository.reportServiceRoutes(if (exclusions && report.state == "applied" && report.detail == null)
                        report.copy(detail = "app_exclusions_active") else report, profile.serviceRouteOwner)
                }
                startServiceRouteRuntime()
            } else if (profile.serviceRoutes?.rules?.isEmpty() == true) {
                val policy = requireNotNull(profile.serviceRoutes)
                serviceScope.launch {
                    try {
                        container.repository.reportServiceRoutes(ServiceRouteReport(policy.revision, policy.fingerprint, "applied", emptyList()), profile.serviceRouteOwner)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) { /* Optional receipt: an offline control plane or an old target never ends the tunnel. */ }
                }
            } else if (container.repository.serviceRouteState.value == "suspended") {
                serviceScope.launch { container.repository.reportSuspendedServiceRoutes(profile.subscriptionId) }
            }
            tunnelHealthPolicy.onTunnelStarted(SystemClock.elapsedRealtime())
            if (automaticTargetServerId == selected.id) {
                automaticRollbackServerId = null
                automaticTargetServerId = null
            }
            // Back on a regular server: the way back from allowlists is done.
            if (!selected.isMobileServer()) container.secureStore.remove(SecureFileStore.ALLOWLIST_RETURN_SERVER)
            val published = lifecycleGate.withLock {
                if (destroyed.get() || !coroutineContext.isActive || !serviceCommands.permitsConnection(generation) ||
                    networkMonitor.activeNetwork(selected.networkRequirement, current = network, currentHealthy = true) != network) return@withLock false
                pendingRegularNetwork = null
                networkMonitor.start()
                startStats()
                startAutoHealing()
                startSmartAutoLive(network, generation, initialRound = true)
                startRelayEntitlementWatchdog(selected, prepared)
                connectionExpiryDeadline?.let(::scheduleProfileExpiry)
                admittedYandexAuth = selected.yandexConfig?.bootstrap?.providerAuth
                startYandexRefresh(prepared)
                lastWhitelistMode = container.whitelistDetector.cachedMode(network)
                VpnStateStore.set(
                    coreOwner,
                    VpnSnapshot(
                        state = VpnConnectionState.CONNECTED,
                        engine = selected.engine,
                        subscriptionId = profile.subscriptionId,
                        serverId = selected.id,
                        serverName = selectedName,
                        serverCountryCode = selected.countryCode,
                        effectiveRoutingProfile = routingProfile,
                        internetCheck = if (selected.engine == TunnelEngineKind.LEVIK_GAME) InternetCheck.UNKNOWN else InternetCheck.CHECKING,
                        whitelistMode = lastWhitelistMode,
                        hotSwitchServerIds = availableHotSwitchIds(),
                        serviceRouteFingerprint = profile.serviceRoutes?.fingerprint,
                    ),
                )
                startMobileServerAutomation()
                startTrafficCheck(selected, network)
                showForeground(VpnConnectionState.CONNECTED, selectedName)
                true
            }
            if (!published) {
                preserveHandoverBarrier()
                stopCoreAndTun()
                if (serviceCommands.permitsAutomaticConnection(generation)) handleUnderlyingNetworkChange()
                return@connection
            }
            runCatching { handoverTun.getAndSet(null)?.close() }
            connectingServer = null
            handoverServer = null
            sharingHost?.let { host ->
                SharingStateStore.update { it.copy(busy = false, error = null, host = host.snapshot(ready = true)) }
                startHostSharingMonitor(host)
            }
            // Android has no end-to-end check at startup: "connected" means the core started.
            // Never treat local loopback port open as VPN liveness; Tsubasa path verification runs separately.
            if (selected.engine == TunnelEngineKind.LEVIK_TSUBASA) {
                recordTsubasaTelemetry(engine, prepared, started = true)
            }
            telemetry.record { it.connected() }
            telemetry.flushSoon()
            AppLogger.i(LOG_TAG, "VPN interface and core started; end-to-end connectivity is monitored separately")
        } catch (error: CancellationException) {
            preserveHandoverBarrier()
            stopCoreAndTun()
            throw error
        } catch (error: Throwable) {
            val failedServerBeforeStop = connectingServer
            val failedNetwork = currentNetwork ?: networkMonitor.activeNetwork()
            val lostDuringHandover = handoverTun.get() != null && connectingServer != null &&
                (error is NetworkSetupException || error is java.io.IOException) &&
                !networkMonitor.isUsable(currentNetwork)
            if (failedServerBeforeStop?.engine == TunnelEngineKind.LEVIK_TSUBASA) {
                recordTsubasaTelemetry(currentEngine, currentPreparedSession, started = false, failed = true)
            }
            preserveHandoverBarrier()
            stopCoreAndTun()
            coroutineContext.ensureActive()
            if (!serviceCommands.permitsConnection(generation)) return@connection
            if (lostDuringHandover) {
                waitForReplacementNetwork(generation)
                return@connection
            }
            AppLogger.e(LOG_TAG, "VPN startup failed", error)
            val (failedStage, failedCode) = progress.failure(error)
            telemetry.record { it.attemptFailed(failedStage, failedCode) }
            // In automatic mode, a failed Tsubasa connect falls back cleanly to an allowed non-Tsubasa transport
            // of the same subscription (NEVER direct egress). Manual mode stays on the user's choice / kill-switch.
            if (failedServerBeforeStop?.engine == TunnelEngineKind.LEVIK_TSUBASA &&
                !manualConnection &&
                container.settings.automaticServer.value &&
                fallbackAttempt == null
            ) {
                val fallbackProfile = runCatching { readPreparedProfile() }.getOrNull()
                val alternative = fallbackProfile?.servers?.firstOrNull { candidate ->
                    candidate.id != failedServerBeforeStop.id &&
                        candidate.engine != TunnelEngineKind.LEVIK_TSUBASA &&
                        candidate.isSmartAutoCandidate(tsubasaAutoEnabled = false) &&
                        !protocolDisabled(candidate) &&
                        !container.appPlatform.underMaintenance(candidate)
                }
                if (alternative != null) {
                    tunnelHealthPolicy.markCandidateFailed(failedServerBeforeStop.id, SystemClock.elapsedRealtime())
                    pendingAutoFallback = PendingAutoFallback(failedServerBeforeStop.id, alternative.id)
                    container.secureStore.put(SecureFileStore.SELECTED_SERVER, alternative.id.encodeToByteArray())
                    VpnStateStore.update(coreOwner) {
                        it.copy(state = VpnConnectionState.RECONNECTING, failure = null)
                    }
                    showForeground(VpnConnectionState.RECONNECTING, null)
                    telemetry.record { it.recovery(RecoveryAction.FAILOVER) }
                    nextAttemptCause = AttemptCause.FAILOVER
                    connectionJob = serviceScope.launch {
                        delay(AUTOMATIC_SWITCH_ROLLBACK_DELAY_MS)
                        connect()
                    }
                    return@connection
                }
            }
            val failedFallback = fallbackAttempt?.takeIf { attempt ->
                attempt.targetServerId == attemptedServerId &&
                    pendingAutoFallback?.targetServerId == attempt.targetServerId
            }
            if (failedFallback != null) {
                pendingAutoFallback = null
                tunnelHealthPolicy.markCandidateFailed(
                    failedFallback.targetServerId,
                    SystemClock.elapsedRealtime(),
                )
                runCatching {
                    container.secureStore.put(
                        SecureFileStore.SELECTED_SERVER,
                        failedFallback.sourceServerId.encodeToByteArray(),
                    )
                }.onFailure { restoreError ->
                    AppLogger.e(LOG_TAG, "Failed to restore server after auto-failover startup failure", restoreError)
                }
                AppLogger.w(
                    LOG_TAG,
                    "Auto-failover candidate failed during startup; returning to previous server",
                )
                VpnStateStore.update(coreOwner) {
                    it.copy(state = VpnConnectionState.RECONNECTING, failure = null)
                }
                showForeground(VpnConnectionState.RECONNECTING, null)
                telemetry.record { it.recovery(RecoveryAction.ROLLBACK) }
                nextAttemptCause = AttemptCause.ROLLBACK
                connectionJob = serviceScope.launch {
                    delay(AUTOMATIC_SWITCH_ROLLBACK_DELAY_MS)
                    connect()
                }
                return@connection
            }
            val failedAllowlistServer = attemptedServerId
                ?.takeIf { fallbackAttempt == null && !manualConnection && allowlistSessionActive() }
                ?.let { id -> runCatching { readPreparedProfile() }.getOrNull()?.servers?.firstOrNull { it.id == id } }
                ?.takeIf(TunnelServer::isMobileServer)
            if (failedAllowlistServer != null && failedNetwork != null && networkMonitor.isCellular(failedNetwork) &&
                (lastWhitelistMode == WhitelistMode.ACTIVE || allowlistsActive(failedNetwork, forceRefresh = false))
            ) {
                // The initial Auto selection may fail before the service's own detector starts.
                lastWhitelistMode = WhitelistMode.ACTIVE
                tunnelHealthPolicy.markCandidateFailed(failedAllowlistServer.id, SystemClock.elapsedRealtime())
                if (advanceAllowlist(failedAllowlistServer, failedNetwork, requireRunning = false) != null) {
                    VpnStateStore.update(coreOwner) {
                        it.copy(state = VpnConnectionState.RECONNECTING, failure = null)
                    }
                    showForeground(VpnConnectionState.RECONNECTING, null)
                    connectionJob = serviceScope.launch {
                        delay(AUTOMATIC_SWITCH_ROLLBACK_DELAY_MS)
                        connect()
                    }
                    return@connection
                }
                // No untried route: use the ordinary rollback/error path once.
            }
            val rollbackServerId = automaticRollbackServerId
                ?.takeIf { automaticTargetServerId == readSelectedServerId() }
            if (rollbackServerId != null) {
                automaticRollbackServerId = null
                automaticTargetServerId = null
                container.secureStore.put(
                    SecureFileStore.SELECTED_SERVER,
                    rollbackServerId.encodeToByteArray(),
                )
                VpnStateStore.update(coreOwner) {
                    it.copy(state = VpnConnectionState.RECONNECTING, failure = null)
                }
                showForeground(VpnConnectionState.RECONNECTING, null)
                telemetry.record { it.recovery(RecoveryAction.ROLLBACK) }
                nextAttemptCause = AttemptCause.ROLLBACK
                connectionJob = serviceScope.launch {
                    delay(AUTOMATIC_SWITCH_ROLLBACK_DELAY_MS)
                    connect()
                }
                return@connection
            }
            val failure = when (error) {
                is UnsatisfiedLinkError -> VpnFailure.CORE_UNAVAILABLE
                is TunnelEngineUnavailableException -> VpnFailure.CORE_UNAVAILABLE
                is TunnelEngineFailureException -> classifyTunnelEngineFailure(error.code)
                is TunnelNetworkRequirementException -> VpnFailure.NETWORK_REQUIREMENT
                is NetworkSetupException -> VpnFailure.NETWORK
                is ApiException.Network -> VpnFailure.NETWORK
                is java.io.IOException -> VpnFailure.NETWORK
                is ApiException.Rejected -> if (error.retryable || error.code == "protocol_disabled") VpnFailure.NETWORK else VpnFailure.INVALID_PROFILE
                is SecurityException -> VpnFailure.PERMISSION_REVOKED
                else -> VpnFailure.INVALID_PROFILE
            }
            val detail = when {
                error is ApiException -> relayAccessFailureDetail(error)
                error is TunnelEngineFailureException -> relayFailureDetail(error.code)
                error is SharingConfigException -> getString(error.messageId)
                error is XrayException -> error.message
                error.cause is XrayException -> error.cause?.message
                else -> error.message?.takeIf { it.isNotBlank() }
            }?.take(MAX_FAILURE_DETAIL_LENGTH)
            VpnStateStore.set(
                coreOwner,
                VpnSnapshot(
                    state = VpnConnectionState.ERROR,
                    failure = failure,
                    failureDetail = detail,
                ),
            )
            val enteredLockdown = enterKillSwitchLockdownLocked(detail)
            endTelemetryAfterFailure(enteredLockdown, failedCode)
            if (!enteredLockdown) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        } finally {
            releaseTransitionWakeLock()
        }
    }

    private suspend fun stopConnection(
        stopService: Boolean,
        preserveError: Boolean = false,
        stopStartId: Int? = null,
        preserveNetworkMonitoring: Boolean = false,
    ) = connectionMutex.withLock {
        if (stopService) clearSharing()
        cancelPauseResumeAlarm()
        lockdownActive = false
        if (preserveNetworkMonitoring) {
            // Rebuilding a tunnel is part of the same foreground VPN session. Retain the
            // previous interface (also when leaving a cellular relay) until its replacement.
            retainHandoverTun()
            VpnStateStore.update(coreOwner) {
                it.copy(state = VpnConnectionState.RECONNECTING, whitelistMode = WhitelistMode.UNKNOWN)
                    .checked(InternetCheck.UNKNOWN)
            }
            showForeground(VpnConnectionState.RECONNECTING, currentServerName)
        } else if (!preserveError) {
            VpnStateStore.update(coreOwner) { state ->
                state.copy(state = VpnConnectionState.STOPPING, failure = null)
            }
        }
        reconnectJob?.cancel()
        reconnectJob = null
        if (!preserveNetworkMonitoring) {
            statsJob?.cancel()
            statsJob = null
        }
        profileExpiryJob?.cancel()
        profileExpiryJob = null
        activeProfileDeadline = null
        admittedYandexAuth = null
        autoHealingJob?.cancel()
        autoHealingJob = null
        yandexRefreshJob?.cancel()
        yandexRefreshJob = null
        relayEntitlementWatchdogJob?.cancel()
        relayEntitlementWatchdogJob = null
        mobileAutomationJob?.cancel()
        mobileAutomationJob = null
        trafficCheckJob?.cancel()
        trafficCheckJob = null
        if (!preserveNetworkMonitoring) networkMonitor.stop(releaseCellular = false)
        stopCoreAndTun()
        if (stopService) {
            retireIdleEngineProcesses()
            handoverServer = null
            runCatching { handoverTun.getAndSet(null)?.close() }
        }
        runCatching { container.trafficHistoryStore.flush() }
        if (preserveNetworkMonitoring) return@withLock
        // onStartCommand and this final decision must run on the same thread: an old OFF
        // must neither remove a newer foreground notification nor stop a newer ON request.
        withContext(Dispatchers.Main.immediate) {
            if (stopStartId != null && !serviceCommands.isLatest(stopStartId)) return@withContext
            if (!preserveError) {
                VpnStateStore.set(coreOwner, VpnSnapshot())
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (stopService) {
                if (stopStartId != null) stopSelfResult(stopStartId) else stopSelf()
            }
        }
    }

    /** A newly established TUN supersedes the previous Android interface even before publication. */
    private fun preserveHandoverBarrier() {
        if (handoverTun.get() == null || serviceCommands.connectionGeneration == null || destroyed.get()) return
        retainHandoverTun()
    }

    private fun retainHandoverTun() {
        tunInterface?.let { tun ->
            handoverTun.getAndSet(tun)?.takeIf { it !== tun }?.let { runCatching { it.close() } }
            tunInterface = null
        }
    }

    /** A second radio loss during startup is recoverable. Keep the listener, TUN and stats
     * fallback alive without starting a reconnect loop or holding a wake lock while offline. */
    private fun waitForReplacementNetwork(generation: Long) {
        container.whitelistDetector.onNetworkChanged(null)
        VpnStateStore.update(coreOwner) {
            it.copy(state = VpnConnectionState.RECONNECTING, whitelistMode = WhitelistMode.UNKNOWN)
                .checked(InternetCheck.OFFLINE)
        }
        if (networkMonitor.activeNetwork() != null) networkEvents.trySend(generation)
    }

    private fun stopCoreAndTun() {
        sharingTrafficControl?.close()
        sharingTrafficControl = null
        sharingMonitorJob?.cancel()
        sharingMonitorJob = null
        SharingStateStore.update { state -> state.copy(host = state.host?.copy(ready = false), guest = state.guest?.copy(connected = false)) }
        retireHotSwitch()
        container.appPlatform.smartAuto.liveSessionStopped(coreOwner)
        smartAutoLiveRuntime?.close()
        smartAutoLiveRuntime = null
        smartAutoLiveConfig?.close()
        smartAutoLiveConfig = null
        privateTrafficProbe?.close()
        privateTrafficProbe = null
        serviceRouteRuntime?.close()
        serviceRouteRuntime = null
        serviceRouteReporter = null
        serviceRouteConfig?.close()
        serviceRouteConfig = null
        container.repository.serviceRoutesStopped()
        if (currentEngine != null) {
            runCatching {
                currentEngine?.stop(coreOwner, currentPreparedSession, coreLease)
            }
        }
        networkMonitor.releaseCellularNetwork()
        smartAutoNativeProbes.forEach { runCatching { it.close() } }
        smartAutoNativeProbes = emptyList()
        coreRunning = false
        coreBoundNetwork = null
        coreLease = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        currentEngineRequest = null
        currentPreparedSession = null
        currentEngineAttempt = null
        currentEngine = null
        currentServer = null
        connectingServer = null
        currentSubscriptionId = null
        currentServerName = null
        currentNetwork = null
        currentBootstrapDnsServer = null
        currentNetworkHealthy = true
        validationLossCheckedNetwork = null
        lastValidationLossWakeAtMs = 0L
        underlyingNetwork.set(null)
    }

    private fun cancelManualHotSwitch() {
        hotSwitchIntent.incrementAndGet()
        hotSwitchOwner?.invalidate()
        hotSwitchJob?.cancel()
        hotSwitchJob = null
        VpnStateStore.update(coreOwner) { it.copy(hotSwitch = null, repair = null) }
    }

    private fun retireHotSwitch() {
        hotSwitchIntent.incrementAndGet()
        hotSwitchOwner?.close()
        hotSwitchOwner = null
        hotSwitchJob?.cancel()
        hotSwitchJob = null
        hotSwitchControl?.close()
        hotSwitchControl = null
        hotSwitchProfile = null
        hotSwitchContexts = emptyMap()
        VpnStateStore.update(coreOwner) { it.copy(hotSwitch = null, repair = null, hotSwitchServerIds = emptySet()) }
    }

    private fun availableHotSwitchIds(): Set<String> {
        val live = smartAutoLiveConfig ?: return emptySet()
        val installed = hotSwitchProfile ?: return emptySet()
        val latest = container.repository.tunnelProfile.value ?: return emptySet()
        if (!coreRunning || lockdownActive || activeProfileDeadline?.isExpired(SystemClock.elapsedRealtime()) == true) return emptySet()
        val service = serviceRouteConfig
        if (service != null && container.repository.activeServiceRoutes.value?.fingerprint != service.policy.fingerprint) return emptySet()
        return hotSwitchEligibleServers(live.originals, installed, latest).filter { source ->
            !protocolDisabled(source) && !container.appPlatform.underMaintenance(source) &&
                hotSwitchContexts[source.id] == container.appPlatform.smartAuto.measurementContext(source) &&
                (service == null || service.policy.exitFor(source)?.state == "enabled")
        }.mapTo(linkedSetOf()) { it.id }
    }

    private fun startHotSwitchOwner(network: Network, generation: Long) {
        val config = smartAutoLiveConfig ?: return
        cancelManualHotSwitch()
        hotSwitchOwner?.close()
        hotSwitchControl?.close()
        val control = ServiceRouteControl(config).also { hotSwitchControl = it }
        val lease = coreLease
        fun alive() = coreRunning && coreLease == lease && smartAutoLiveConfig === config && currentNetwork == network &&
            !destroyed.get() && serviceCommands.permitsAutomaticConnection(generation) &&
            activeProfileDeadline?.isExpired(SystemClock.elapsedRealtime()) != true
        hotSwitchOwner = HotSwitchMainOwner(
            initialId = config.initial.id,
            candidateIds = config.candidates.mapTo(linkedSetOf()) { it.id },
            preflight = { id -> probeHotSwitchMain(config, id) },
            install = { id, guard, beforeWrite -> connectionMutex.withLock {
                check(alive() && guard()) { "Live main selection changed" }
                val candidate = config.candidates.first { it.id == id }
                val source = config.originals.first { it.id == id }
                val routes = serviceRouteRuntime
                val exit = serviceRouteConfig?.policy?.exitFor(source)
                if (serviceRouteConfig != null) {
                    check(exit?.state == "enabled" && routes != null) { "Ordinary main route unavailable" }
                    check(routes.awaitReady()) { "Main route control unavailable" }
                }
                check(alive() && guard()) { "Live main selection changed" }
                check(sourceMatchesLiveProfile(source)) { "Installed main source changed" }
                beforeWrite()
                control.override(ServiceRouteConfig.MAIN, candidate.tag)
                // Remember an acknowledged MAIN even if intent is cancelled during
                // the RPC. The runtime then suppresses further stale policy writes.
                if (routes != null && exit != null) routes.commitExternalMain(exit.exitId, candidate.tag) { alive() && guard() }
                check(alive() && guard()) { "Live main selection changed" }
            } },
            failed = { stage, error -> AppLogger.w(LOG_TAG, "HotSwitch $stage: ${error.javaClass.simpleName}") },
            confirmed = { id ->
                if (alive()) {
                    val source = config.originals.first { it.id == id }
                    if (currentServer?.id != id) trafficCheckJob?.cancel()
                    config.installed(id)
                    currentServer = source
                    currentServerName = source.name
                    val checkedDuringRepair = VpnStateStore.state.value.repair == RepairState.TESTING
                    VpnStateStore.update(coreOwner) { snapshot ->
                        if (snapshot.state == VpnConnectionState.CONNECTED) snapshot.copy(serverId = id,
                            serverName = source.name, serverCountryCode = source.countryCode, engine = source.engine,
                            mainSelectionCertain = true, repair = snapshot.repair?.takeIf { it == RepairState.TESTING })
                            .checked(if (snapshot.serverId == id) snapshot.internetCheck else InternetCheck.CHECKING) else snapshot
                    }
                    serviceScope.launch(Dispatchers.Main.immediate) {
                        if (alive() && currentServer?.id == id && VpnStateStore.state.value.state == VpnConnectionState.CONNECTED) {
                            if (!container.settings.automaticServer.value && !checkedDuringRepair)
                                startTrafficCheck(source, network)
                            showForeground(VpnConnectionState.CONNECTED, currentServerName)
                        }
                    }
                }
            },
        )
    }

    private suspend fun persistLiveMain(owner: HotSwitchMainOwner, id: String, canPersist: () -> Boolean = { true }): Boolean = connectionMutex.withLock {
        if (canPersist() && hotSwitchOwner === owner && owner.certain && owner.currentId == id && coreRunning && currentServer?.id == id) {
            try { container.repository.selectServer(id); true }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { AppLogger.w(LOG_TAG, "HotSwitch selection could not be saved"); false }
        } else false
    }

    private fun sourceMatchesLiveProfile(source: TunnelServer): Boolean {
        val installed = hotSwitchProfile ?: return false
        val latest = container.repository.tunnelProfile.value ?: return false
        return canReuseInstalledHotSwitchProfile(installed, latest) &&
            latest.servers.firstOrNull { it.id == source.id } == source &&
            hotSwitchContexts[source.id] == container.appPlatform.smartAuto.measurementContext(source) &&
            !protocolDisabled(source) && !container.appPlatform.underMaintenance(source)
    }

    /** One temporary MAIN change. No restart, account rule change or persisted manual selection. */
    private fun repairInternet(server: TunnelServer, network: Network) {
        val generation = serviceCommands.connectionGeneration ?: return
        val owner = hotSwitchOwner
        val profile = container.repository.tunnelProfile.value
        val pool = smartAutoLiveConfig?.originals.orEmpty()
        val ids = availableHotSwitchIds()
        if (owner == null || !owner.certain || owner.currentId != server.id || server.id !in ids ||
            profile == null || server.isMobileServer() || sharingHost != null || sharingGuest != null ||
            container.settings.routingPreset.value == RoutingPreset.BLOCKED_ONLY ||
            ids.none { it != server.id } || reconnectJob?.isActive == true || hotSwitchJob?.isActive == true ||
            networkChanges.hasPendingHandover() || mobileEvaluationMutex.isLocked) {
            VpnStateStore.update(coreOwner) { it.copy(repair = RepairState.NO_ALTERNATIVE) }
            return
        }
        val automatic = container.settings.automaticServer.value
        val lease = coreLease
        val intent = hotSwitchIntent.incrementAndGet()
        fun current() = hotSwitchIntent.get() == intent && hotSwitchOwner === owner && currentNetwork == network &&
            coreLease == lease && coreRunning && !destroyed.get() && serviceCommands.permitsConnection(generation)
        fun eligible() = current() && container.repository.tunnelProfile.value === profile &&
            container.settings.automaticServer.value == automatic && sharingHost == null && sharingGuest == null &&
            VpnStateStore.state.value.state == VpnConnectionState.CONNECTED && !networkChanges.hasPendingHandover()
        smartAutoLiveRuntime?.close()
        smartAutoLiveRuntime = null
        autoHealingJob?.cancel()
        trafficCheckJob?.cancel()
        owner.invalidate()
        VpnStateStore.update(coreOwner) { it.copy(repair = RepairState.TESTING) }
        showForeground(VpnConnectionState.CONNECTED, currentServerName)
        hotSwitchJob = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var result = RepairState.CANCELLED
            try {
                // Publish the job handle before the first network operation.
                kotlinx.coroutines.yield()
                val target = withTimeoutOrNull(15_000L) {
                    container.appPlatform.fastestOfKind(server, pool.filter { it.id in ids }, System.currentTimeMillis(), includeCurrent = false)
                }
                if (!eligible()) return@launch
                if (target == null || target.id == server.id) {
                    result = RepairState.NO_ALTERNATIVE
                    return@launch
                }
                val selected = owner.select(target.id, canCommit = {
                    eligible() && target.id in availableHotSwitchIds() && currentServer === server
                }, verifyTraffic = {
                    val vpn = awaitVpnNetwork(::vpnNetwork)
                    vpn != null && container.appPlatform.smartAuto.checkTraffic(vpn) != null
                })
                result = when (selected.outcome) {
                    HotSwitchMainOwner.Outcome.APPLIED -> RepairState.RESTORED
                    HotSwitchMainOwner.Outcome.FAILED -> RepairState.FAILED
                    HotSwitchMainOwner.Outcome.UNSUPPORTED -> RepairState.NO_ALTERNATIVE
                    HotSwitchMainOwner.Outcome.CANCELLED -> RepairState.CANCELLED
                    HotSwitchMainOwner.Outcome.UNCERTAIN -> RepairState.UNCONFIRMED
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                result = RepairState.FAILED
            } finally {
                if (current()) {
                    val finalResult = if (owner.certain) result else RepairState.UNCONFIRMED
                    VpnStateStore.update(coreOwner) { s ->
                        if (!current() || s.repair != RepairState.TESTING) s else
                            s.copy(repair = finalResult, mainSelectionCertain = owner.certain)
                                .checked(when (finalResult) {
                                    RepairState.RESTORED -> InternetCheck.VERIFIED
                                    RepairState.UNCONFIRMED -> InternetCheck.UNKNOWN
                                    else -> InternetCheck.BLOCKED
                                })
                    }
                    serviceScope.launch(Dispatchers.Main.immediate) {
                        if (current() && VpnStateStore.state.value.state == VpnConnectionState.CONNECTED) {
                            showForeground(VpnConnectionState.CONNECTED, currentServerName)
                            startSmartAutoLive(network, generation)
                        }
                    }
                }
            }
        }
    }

    private fun requestManualHotSwitch(serverId: String) {
        cancelManualHotSwitch()
        if (!coreRunning || lockdownActive || VpnStateStore.state.value.state != VpnConnectionState.CONNECTED) return
        val owner = hotSwitchOwner
        val source = smartAutoLiveConfig?.originals?.firstOrNull { it.id == serverId }
        val intent = hotSwitchIntent.get()
        val lease = coreLease
        if (owner == null || serverId !in availableHotSwitchIds()) {
            VpnStateStore.update(coreOwner) { it.copy(hotSwitch = HotSwitchSnapshot(HotSwitchPhase.FAILED, serverId, source?.name),
                hotSwitchServerIds = availableHotSwitchIds()) }
            return
        }
        container.settings.setAutomaticServer(false)
        smartAutoLiveRuntime?.close()
        smartAutoLiveRuntime = null
        trafficCheckJob?.cancel()
        startAutoHealing()
        VpnStateStore.update(coreOwner) { it.copy(hotSwitch = HotSwitchSnapshot(HotSwitchPhase.PREPARING, serverId, source?.name),
            mainSelectionCertain = owner.certain, hotSwitchServerIds = availableHotSwitchIds()) }
        hotSwitchJob = serviceScope.launch {
            val result = run {
                acquireTransitionWakeLock()
                try {
                    owner.select(serverId, canCommit = {
                        intent == hotSwitchIntent.get() && hotSwitchOwner === owner && coreLease == lease &&
                            !container.settings.automaticServer.value && serverId in availableHotSwitchIds()
                    })
                } finally {
                    releaseTransitionWakeLock()
                }
            }
            if (intent != hotSwitchIntent.get() || hotSwitchOwner !== owner || coreLease != lease ||
                VpnStateStore.state.value.state != VpnConnectionState.CONNECTED) return@launch
            val saved = result.outcome != HotSwitchMainOwner.Outcome.APPLIED || persistLiveMain(owner, serverId)
            val phase = when (result.outcome) {
                HotSwitchMainOwner.Outcome.APPLIED -> HotSwitchPhase.APPLIED
                HotSwitchMainOwner.Outcome.UNCERTAIN -> HotSwitchPhase.UNCERTAIN
                HotSwitchMainOwner.Outcome.CANCELLED -> null
                else -> HotSwitchPhase.FAILED
            }
            if (intent != hotSwitchIntent.get() || hotSwitchOwner !== owner) return@launch
            VpnStateStore.update(coreOwner) { it.copy(hotSwitch = phase?.let { value -> HotSwitchSnapshot(value, serverId, source?.name, saved) },
                mainSelectionCertain = owner.certain, hotSwitchServerIds = availableHotSwitchIds()) }
            // A rejected preflight can leave the incumbent's startup check cancelled.
            if (owner.certain && result.outcome != HotSwitchMainOwner.Outcome.APPLIED &&
                trafficCheckJob?.isActive != true && VpnStateStore.state.value.internetCheck == InternetCheck.CHECKING) {
                currentNetwork?.let { network -> currentServer?.let { startTrafficCheck(it, network) } }
            }
            if (!owner.certain) showForeground(VpnConnectionState.CONNECTED, null, serverCountryCode = null)
        }
    }

    private fun requestAutomaticSelection() {
        cancelManualHotSwitch()
        container.settings.setAutomaticServer(true)
        smartAutoLiveRuntime?.close()
        smartAutoLiveRuntime = null
        val network = currentNetwork ?: return
        val generation = serviceCommands.connectionGeneration ?: return
        if (!coreRunning || !serviceCommands.permitsAutomaticConnection(generation)) return
        // Enabling Auto adopts the working main. A measured improvement or a confirmed failure,
        // rather than a rank of empty pings, is what permits the runtime to change it.
        if (hotSwitchOwner != null && smartAutoLiveConfig != null) {
            startSmartAutoLive(network, generation, initialRound = false)
        } else {
            // Native/manual sessions without a hot-switch pool keep running and acquire the
            // existing recovery path. Service routes already own their individual exit health.
            currentServer?.let { startTrafficCheck(it, network) }
            startAutoHealing()
        }
    }

    private fun startServiceRouteRuntime() {
        val config = serviceRouteConfig ?: return
        val reporter = serviceRouteReporter ?: return
        val lease = coreLease
        val serversByTag = container.repository.tunnelProfile.value?.servers.orEmpty().associateBy { it.tag }
        serviceRouteRuntime = ServiceRouteRuntime(
            config,
            serviceScope,
            smartAutoLiveConfig,
            candidateAllowed = { candidate ->
                serversByTag[candidate.outboundTag]?.let(::protocolDisabled) != true
            },
            interactive = container.powerState.interactive,
        ) { report ->
            if (coreRunning && coreLease == lease && serviceRouteConfig === config) reporter(report)
        }.also { it.start() }
    }

    private fun reconnectWithServiceRoutes(target: RequiredConnectionTarget) {
        val generation = serviceCommands.connectionGeneration ?: return
        val reconnect = serviceScope.launch(start = CoroutineStart.LAZY) {
            connectionMutex.withLock {
                if (!coreRunning || !serviceCommands.permitsConnection(generation) ||
                    sharingHost != null || sharingGuest != null ||
                    VpnStateStore.state.value.state != VpnConnectionState.CONNECTED ||
                    currentSubscriptionId != target.subscriptionId || currentServer?.id != target.serverId ||
                    currentServer?.let(::protocolDisabled) == true
                ) return@launch
                if (tunInterface == null) return@launch
                if (!hotSwitchReconnectTargetExists(container.repository.tunnelProfile.value, target.subscriptionId, target.serverId)) return@launch
            }
            stopConnection(stopService = false, preserveNetworkMonitoring = true)
            coroutineContext.ensureActive()
            if (serviceCommands.permitsConnection(generation)) connect(required = target)
        }
        serviceCommands.trackReconnect(generation, reconnect)
        reconnect.start()
    }

    /** [initialRound]: a fresh connection, which went up without measuring, measures every route first. */
    private fun startSmartAutoLive(network: Network, generation: Long, initialRound: Boolean = false) {
        // Sharing inbounds bypass the owner's TUN counters. Until per-inbound accounting is
        // available, suspend optimization for the entire sharing session (failure recovery stays).
        if (sharingHost != null || sharingGuest != null) return
        val config = smartAutoLiveConfig ?: return
        val lease = coreLease
        container.appPlatform.smartAuto.liveSessionStarted(coreOwner)
        fun enabled() = coreRunning && coreLease == lease && smartAutoLiveConfig === config && currentNetwork == network &&
            !destroyed.get() && container.settings.automaticServer.value && serviceCommands.permitsAutomaticConnection(generation)
        smartAutoLiveRuntime?.close()
        smartAutoLiveRuntime = null
        if (!container.settings.automaticServer.value) {
            startAutoHealing()
            return
        }
        autoHealingJob?.cancel()
        autoHealingJob = null
        smartAutoLiveRuntime = SmartAutoLiveRuntime(config, serviceScope, network, container.appPlatform.smartAuto,
            contexts = hotSwitchContexts,
            initialRound = initialRound,
            enabled = ::enabled,
            currentId = { currentServer?.id },
            heavyTraffic = { VpnStateStore.state.value.let { it.downloadBytesPerSecond + it.uploadBytesPerSecond > 512 * 1024 } },
            metered = { getSystemService(ConnectivityManager::class.java)?.getNetworkCapabilities(network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true },
            interactive = container.powerState.interactive,
            probeTargets = { SmartRouteProber.targets(container.allowlistProbes.current()) },
            onDataVerified = verified@{ id ->
                val server = currentServer ?: return@verified
                val owner = hotSwitchOwner ?: return@verified
                if (!enabled() || server.id != id || !owner.certain || owner.currentId != id) return@verified
                recordInternet(server, network, InternetCheck.VERIFIED)
                currentNetworkHealthy = true
                freezeDetector.checkPassed()
                val intent = hotSwitchIntent.get()
                serviceScope.launch {
                    // A handover uses a scoped target before startup; save only the actual verified main.
                    persistLiveMain(owner, id) { enabled() && intent == hotSwitchIntent.get() }
                }
            },
            onRoutePoolUnreachable = {
                if (enabled() && !networkMonitor.isValidated(network)) {
                    val requirement = currentServer?.networkRequirement ?: TunnelNetworkRequirement.ANY
                    if (networkMonitor.hasValidatedAlternative(requirement, excluding = network)) {
                        serviceScope.launch(Dispatchers.IO) {
                            if (enabled() && !container.appPlatform.smartAuto.physicalWorks(network)) {
                                onCurrentTunnelUnhealthy(network)
                            }
                        }
                    }
                }
            },
            refreshLoad = { container.appPlatform.refreshNodeLoad(maxAgeMs = 15_000L, waitMs = 1_200L) },
            readTraffic = { control -> if (serviceRouteConfig != null) serviceRouteRuntime?.tunTrafficCounters() else control?.tunTrafficCounters() },
            mainHealth = { healthy ->
                if (enabled()) {
                    if (healthy) currentNetworkHealthy = true
                    serviceRouteRuntime?.automaticMainHealth(healthy)
                }
            },
            sharedControl = hotSwitchControl,
            uidTrafficBytes = {
                val uid = Process.myUid()
                supportedUidTrafficTotalOrNull(
                    rx = TrafficStats.getUidRxBytes(uid),
                    tx = TrafficStats.getUidTxBytes(uid),
                )
            },
            install = install@ { candidate, _, canSwitch ->
                val source = config.originals.firstOrNull { it.id == candidate.id }
                val previous = currentServer
                val owner = hotSwitchOwner
                if (source == null || previous == null || owner == null || !enabled()) false else {
                    val intent = hotSwitchIntent.get()
                    VpnStateStore.update(coreOwner) { it.copy(hotSwitch = HotSwitchSnapshot(HotSwitchPhase.PREPARING, source.id, source.name)) }
                    val result = owner.select(candidate.id, canCommit = {
                        enabled() && !container.appPlatform.isProtocolDisabled(source, network) &&
                            !container.appPlatform.underMaintenance(source) && canSwitch()
                    }, proven = true)
                    if (!enabled() || intent != hotSwitchIntent.get() || hotSwitchOwner !== owner) return@install false
                    if (result.outcome == HotSwitchMainOwner.Outcome.APPLIED) {
                        currentNetworkHealthy = true
                        container.appPlatform.smartAuto.reportSwitch(SmartSwitch(previous.id, previous.smartProtocol(), source.id, source.smartProtocol(), SmartSwitchReason.PATH_QUALITY))
                        val saved = persistLiveMain(owner, source.id)
                        if (enabled() && intent == hotSwitchIntent.get() && hotSwitchOwner === owner &&
                            owner.certain && owner.currentId == source.id && currentServer === source) {
                            VpnStateStore.update(coreOwner) { it.verifiedAutomaticSwitch(source.id, saved) }
                            freezeDetector.checkPassed()
                            refreshConnectionNotification(source, network)
                        }
                        true
                    } else {
                        VpnStateStore.update(coreOwner) { it.copy(mainSelectionCertain = owner.certain, hotSwitch =
                            if (!owner.certain) HotSwitchSnapshot(HotSwitchPhase.UNCERTAIN, source.id, source.name) else null) }
                        false
                    }
                }
            },
        ).also { it.start() }
    }

    /** Levik Game carries only the selected games; null for every other server. */
    private fun gamePackagesFor(server: TunnelServer): Set<String>? {
        if (server.engine != TunnelEngineKind.LEVIK_GAME) return null
        // Saved or imported choices are checked again: only installed games without a VPN of their own.
        val packages = GameApps.eligible(packageManager, container.settings.gamePackages.value, packageName)
        if (packages.isEmpty()) throw TunnelEngineFailureException("game_no_apps")
        return packages
    }

    private fun appAdBlockRouting(profile: PreparedTunnelProfile, gamePackages: Set<String>?): AppAdBlockRouting {
        val settings = container.settings
        val filter = settings.appAdBlock.value
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || filter.mode == AppAdBlockMode.OFF ||
            !settings.hasInstalledAppsConsent()
        ) return AppAdBlockRouting.OFF
        val (mode, packages) = if (gamePackages != null) SplitTunnelMode.ALLOWED to gamePackages else withAccountDirectApps(
            settings.splitTunnelMode.value,
            settings.splitTunnelPackages.value,
            if (BuildConfig.IS_PLAY_DISTRIBUTION) emptyList() else profile.directApps,
        )
        container.appAdBlockCatalog.load()
        return AppAdBlockRouting.install(
            packageManager, filter, container.appAdBlockCatalog.current()?.domains.orEmpty(), mode, packages, packageName,
        )
    }

    private fun establishTun(
        serverName: String,
        tunPlan: TunPlan,
        gamePackages: Set<String>? = null,
    ): ParcelFileDescriptor {
        val useNativeExclusions = VpnRoutes.supportsNativeExclusions()
        return try {
            establishTun(serverName, tunPlan, useNativeExclusions, gamePackages)
        } catch (error: RuntimeException) {
            if (!VpnRoutes.shouldRetryWithCompatibleRoutes(useNativeExclusions, error)) {
                throw error
            }
            AppLogger.w(
                LOG_TAG,
                "Android rejected native VPN route exclusions; retrying with compatible routes",
                error,
            )
            establishTun(serverName, tunPlan, useNativeExclusions = false, gamePackages = gamePackages)
        }
    }

    private fun establishTun(
        serverName: String,
        tunPlan: TunPlan,
        useNativeExclusions: Boolean,
        gamePackages: Set<String>?,
    ): ParcelFileDescriptor {
        val configureIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_APP,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // The account's rules (bank apps directly, say) reach the Direct build only.
        val accountDirectApps = if (BuildConfig.IS_PLAY_DISTRIBUTION) {
            emptyList()
        } else {
            runCatching { readPreparedProfile().directApps }.getOrDefault(emptyList())
        }
        val (splitMode, splitPackages) = withAccountDirectApps(
            container.settings.splitTunnelMode.value,
            container.settings.splitTunnelPackages.value,
            accountDirectApps,
        )

        return Builder()
            .setSession(getString(R.string.vpn_session_name, serverName))
            .setConfigureIntent(configureIntent)
            .setMtu(tunPlan.mtu)
            .apply {
                tunPlan.addresses.forEach { address ->
                    addAddress(address.address, address.prefixLength)
                }
                tunPlan.dnsServers.forEach(::addDnsServer)
            }
            .setBlocking(true)
            .apply {
                // With no IPv6 address, DNS or route, Android blocks the family
                // before accepting a connection. Do not call allowFamily:
                // that would permit fallback to the physical network.
                VpnRoutes.apply(this, useNativeExclusions, includeIpv6 = tunPlan.ipv6Enabled)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setMetered(false)
                }
                // Android excludes the app UID before IP/domain routing, on every server.
                // Levik Game: only the selected games enter the VPN, whatever the split settings.
                applySplitTunnelApplications(
                    mode = if (gamePackages != null) SplitTunnelMode.ALLOWED else splitMode,
                    configuredPackages = gamePackages ?: splitPackages,
                    vpnPackageName = packageName,
                    addAllowed = { pkg ->
                        try {
                            addAllowedApplication(pkg)
                        } catch (_: PackageManager.NameNotFoundException) {
                            // Saved selections may include apps that were uninstalled.
                        }
                    },
                    addDisallowed = { pkg ->
                        try {
                            addDisallowedApplication(pkg)
                        } catch (_: PackageManager.NameNotFoundException) {
                            // Do not swallow other failures and silently tunnel excluded apps.
                        }
                    },
                )
            }
            .establish()
            ?: throw NetworkSetupException("Android denied the VPN interface")
    }

    private fun protectPingSocket(socket: Socket): Boolean {
        if (!coreRunning) return true
        val network = underlyingNetwork.get() ?: return false
        return try {
            network.bindSocket(socket)
            protect(socket)
        } catch (_: Exception) {
            false
        }
    }

    private fun protectPingDatagramSocket(socket: DatagramSocket): Boolean {
        if (!coreRunning) return true
        val network = underlyingNetwork.get() ?: return false
        return try {
            network.bindSocket(socket)
            protect(socket)
        } catch (_: Exception) {
            false
        }
    }

    private fun serverUsesPhysicalBootstrapDns(
        server: TunnelServer,
        allowAutomaticStartupCandidate: Boolean = !coreRunning && reconnectJob?.isActive != true,
    ): Boolean =
        usesPhysicalBootstrapDns(
            engine = server.engine,
            smartAutoLive = smartAutoLiveConfig != null,
            automaticRegularCandidate = allowAutomaticStartupCandidate &&
                sharingHost == null &&
                container.settings.automaticServer.value &&
                server.isSmartAutoCandidate(),
        )

    private suspend fun resolveBootstrapDnsServer(
        server: TunnelServer,
        network: Network,
        allowAutomaticStartupCandidate: Boolean = !coreRunning && reconnectJob?.isActive != true,
    ): String? {
        if (!serverUsesPhysicalBootstrapDns(server, allowAutomaticStartupCandidate)) return null
        val dnsServer = networkMonitor.awaitBootstrapDnsServer(network)
        if (dnsServer == null && server.engine == TunnelEngineKind.XRAY &&
            requiresBootstrapDns(ServerPinger.extractEndpoint(server.outbound)?.first)
        ) {
            // An unprotected/system fallback can resolve through our own TUN after startup.
            // Wait for the physical network to supply a resolver instead of looping or using
            // a public DNS endpoint that may be blocked by the mobile allow-list.
            throw NetworkSetupException("Underlying network DNS is unavailable")
        }
        return dnsServer
    }

    private suspend fun enforceNetworkRequirement(
        server: TunnelServer,
        network: Network,
    ) {
        if (server.networkRequirement == TunnelNetworkRequirement.ANY) return
        val violation = tunnelNetworkRequirementViolation(
            requirement = server.networkRequirement,
            isCellularNetwork = networkMonitor.isCellular(network),
        )
        if (violation != null) throw TunnelNetworkRequirementException(violation)
    }

    /** One probe loop per live cellular connection. Capability callbacks only change the binding. */
    private fun startMobileServerAutomation() {
        mobileAutomationJob?.cancel()
        allowlistProbeWake.tryReceive()
        val network = currentNetwork ?: return
        if (currentServer?.engine == TunnelEngineKind.LEVIK_GAME || !networkMonitor.isCellular(network)) return
        allowlistProbeSchedule.reset()
        mobileAutomationJob = serviceScope.launch {
            awaitDelayOrWake(MOBILE_AUTOMATION_INITIAL_DELAY_MS, allowlistProbeWake)
            while (isActive && coreRunning && currentNetwork == network && coreBoundNetwork == network) {
                evaluateMobileServerPolicy(network)
                if (mobileSwitchPolicy.hasPendingCandidate()) {
                    // A burst of health checks must not count the same cached answer twice.
                    delay(mobileSwitchPolicy.confirmationDelayMs(SystemClock.elapsedRealtime(), MOBILE_CONFIRM_INTERVAL_MS))
                    allowlistProbeWake.tryReceive()
                    continue
                }
                val waitMs = allowlistProbeSchedule.next(lastWhitelistMode, currentServer?.isMobileServer() == true)
                val screenOffSteady = !container.powerState.interactive.value && lastWhitelistMode != WhitelistMode.UNKNOWN
                awaitDelayOrWake(
                    timeoutMs = if (screenOffSteady) maxOf(waitMs, MOBILE_SCREEN_OFF_INTERVAL_MS) else waitMs,
                    wake = allowlistProbeWake,
                    interactive = container.powerState.interactive,
                    waitForInteractive = screenOffSteady,
                    minInteractiveDelayMs = if (screenOffSteady) waitMs else 0L,
                )
            }
        }
    }

    private fun wakeAllowlistProbe() {
        if (mobileAutomationJob?.isActive != true) return
        allowlistProbeSchedule.reset()
        allowlistProbeWake.trySend(Unit)
    }

    private suspend fun evaluateMobileServerPolicy(network: Network) =
        mobileEvaluationMutex.withLock {
            val generation = serviceCommands.connectionGeneration ?: return@withLock
            val lease = coreLease
            fun current() = serviceCommands.permitsAutomaticConnection(generation) && pendingRegularNetwork == null &&
                coreRunning && !lockdownActive && coreLease == lease && currentNetwork == network &&
                coreBoundNetwork == network && !networkChanges.hasPendingHandover() &&
                VpnStateStore.state.value.repair != RepairState.TESTING
            val server = connectionMutex.withLock { currentServer?.takeIf { current() } } ?: return@withLock

            val probed = try {
                container.whitelistDetector.detect(network, forceRefresh = true)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                WhitelistMode.UNKNOWN
            }
            // Leaving the mobile server already failed on this network: one "open" answer is not enough.
            val mode = if (probed == WhitelistMode.INACTIVE && allowlistHeld(network)) WhitelistMode.UNKNOWN else probed
            if (!current() || currentServer !== server ||
                networkMonitor.activeNetwork(current = currentNetwork, currentHealthy = effectiveCurrentNetworkHealthy()) != network
            ) return@withLock
            lastWhitelistMode = mode
            VpnStateStore.update(coreOwner) { snapshot ->
                snapshot.copy(whitelistMode = mode)
            }
            if (mode == WhitelistMode.UNKNOWN) {
                mobileSwitchPolicy.resetCandidate()
                return@withLock
            }
            // Allowlists went off: the next time they come on, they move the user again.
            if (mode == WhitelistMode.INACTIVE) allowlistOverride = false

            val returnServerId = readSecureString(SecureFileStore.ALLOWLIST_RETURN_SERVER)
            val decision = mobileSwitchPolicy.evaluate(
                automaticServer = container.settings.automaticServer.value,
                currentServerIsMobile = server.isMobileServer(),
                physicalNetworkIsCellular = networkMonitor.isCellular(network),
                whitelistMode = mode,
                networkIdentity = network.toString(),
                nowMs = SystemClock.elapsedRealtime(),
                returnPending = returnServerId != null,
                userOverride = allowlistOverride,
            )
            if (decision == MobileServerSwitchDecision.NONE) return@withLock

            val profile = runCatching { readPreparedProfile() }.getOrNull() ?: return@withLock
            val target = when (decision) {
                MobileServerSwitchDecision.TO_MOBILE -> {
                    allowlistLadder.reset()
                    allowlistTarget(profile, server, network)
                }
                MobileServerSwitchDecision.TO_REGULAR -> returnTarget(profile, returnServerId, network)
                MobileServerSwitchDecision.NONE -> null
            } ?: return@withLock
            connectionMutex.withLock switch@{
                if (!current() || currentServer !== server ||
                    networkMonitor.activeNetwork(current = network, currentHealthy = effectiveCurrentNetworkHealthy()) != network
                ) return@switch
                if (server.isMobileServer()) {
                    allowlistLadder.reset()
                } else {
                    container.secureStore.put(SecureFileStore.LAST_REGULAR_SERVER, server.id.encodeToByteArray())
                    // Where the user returns when allowlists end, whether Auto chose it or they did.
                    container.secureStore.put(SecureFileStore.ALLOWLIST_RETURN_SERVER, server.id.encodeToByteArray())
                }
                container.secureStore.put(
                    SecureFileStore.SELECTED_SERVER,
                    target.id.encodeToByteArray(),
                )
                automaticRollbackServerId = server.id
                automaticTargetServerId = target.id
                allowlistOffSource = if (decision == MobileServerSwitchDecision.TO_REGULAR) server.id to network else null
                val reason = if (decision == MobileServerSwitchDecision.TO_MOBILE) {
                    SmartSwitchReason.ALLOWLIST_ON
                } else {
                    SmartSwitchReason.ALLOWLIST_OFF
                }
                container.appPlatform.smartAuto.reportSwitch(
                    SmartSwitch(server.id, server.smartProtocol(), target.id, target.smartProtocol(), reason),
                )
                AppLogger.i(
                    LOG_TAG,
                    "Carrier policy changed; automatically switching server class",
                )
                nextAttemptCause = AttemptCause.NETWORK_CHANGE
                connectionJob?.cancel()
                connectionJob = serviceScope.launch {
                    stopConnection(stopService = false, preserveNetworkMonitoring = true)
                    if (serviceCommands.permitsAutomaticConnection(generation)) connect()
                }
            }
        }

    private fun allowlistHeld(network: Network): Boolean =
        allowlistHold?.let { (held, untilMs) -> held == network && SystemClock.elapsedRealtime() < untilMs } == true

    /**
     * Allowlists seemed to end and the app left a mobile server, but the regular
     * server carries nothing on the same mobile network: the probe was wrong.
     * Back to the mobile server, which this network then keeps for a while.
     */
    private suspend fun returnAfterFalseAllowlistEnd(current: TunnelServer, network: Network): Boolean {
        val (sourceId, sourceNetwork) = allowlistOffSource ?: return false
        allowlistOffSource = null
        if (sourceNetwork != network || !networkMonitor.isCellular(network)) return false
        val source = runCatching { readPreparedProfile() }.getOrNull()?.servers
            ?.firstOrNull { it.id == sourceId && it.isMobileServer() } ?: return false
        val accepted = connectionMutex.withLock {
            coreRunning && currentServer === current && currentNetwork == network && coreBoundNetwork == network &&
                !networkChanges.hasPendingHandover()
        }
        if (!accepted) return false
        allowlistHold = network to SystemClock.elapsedRealtime() + ALLOWLIST_HOLD_MS
        lastWhitelistMode = WhitelistMode.UNKNOWN
        pendingAutoFallback = null
        container.secureStore.put(SecureFileStore.ALLOWLIST_RETURN_SERVER, current.id.encodeToByteArray())
        container.secureStore.put(SecureFileStore.SELECTED_SERVER, source.id.encodeToByteArray())
        container.appPlatform.smartAuto.reportSwitch(
            SmartSwitch(current.id, current.smartProtocol(), source.id, source.smartProtocol(), SmartSwitchReason.PROTOCOL_FAILED),
        )
        AppLogger.w(LOG_TAG, "Allowlists: the regular server carries nothing on this mobile network; back to the mobile server")
        VpnStateStore.update(coreOwner) { it.copy(whitelistMode = WhitelistMode.UNKNOWN) }
        nextAttemptCause = AttemptCause.NETWORK_CHANGE
        connectionJob?.cancel()
        connectionJob = serviceScope.launch {
            stopConnection(stopService = false)
            connect()
        }
        return true
    }

    /** Whether the app itself moved this connection for allowlists, or Auto may. */
    private fun allowlistSessionActive(): Boolean =
        container.settings.automaticServer.value ||
            readSecureString(SecureFileStore.ALLOWLIST_RETURN_SERVER) != null

    /**
     * The mobile server to try under allowlists: Smart Auto's best among those
     * not tried yet, where the one that last carried traffic on this network
     * leads its group (signed-in relays, ordinary servers, other relays).
     */
    private suspend fun allowlistTarget(
        profile: PreparedTunnelProfile,
        current: TunnelServer,
        network: Network?,
    ): TunnelServer? {
        val nowMs = SystemClock.elapsedRealtime()
        val tried = allowlistLadder.ids()
        val pool = profile.servers.filter { server ->
            server.id != current.id && server.id !in tried && isAllowlistCandidate(server, nowMs)
        }
        if (pool.isEmpty()) return null
        val ranked = container.appPlatform.smartAuto.rankAllowlist(pool, measureLatencies(pool), network)
        return ranked.firstNotNullOfOrNull { item -> pool.firstOrNull { it.id == item.id } }
    }

    private fun isAllowlistCandidate(server: TunnelServer, nowMs: Long): Boolean =
        server.isMobileServer() &&
            !server.isHomeRoadServer() &&
            !protocolDisabled(server) &&
            !container.appPlatform.underMaintenance(server) &&
            tunnelHealthPolicy.isCandidateEligible(server.id, nowMs) &&
            // Yandex needs the user's own sign-in; without it the server cannot start.
            (server.engine != TunnelEngineKind.LEVIK_YANDEX || server.hasUsableYandexAuth())

    /**
     * Where to go when allowlists end: the server used before them unless it
     * is gone or under maintenance, else Smart Auto's best regular server.
     */
    private suspend fun returnTarget(
        profile: PreparedTunnelProfile,
        returnServerId: String?,
        network: Network?,
    ): TunnelServer? {
        val saved = (returnServerId ?: readSecureString(SecureFileStore.LAST_REGULAR_SERVER))
            ?.let { id -> profile.servers.firstOrNull { it.id == id } }
            ?.takeIf { !it.isMobileServer() && !protocolDisabled(it) && !container.appPlatform.underMaintenance(it) }
        if (saved != null) return saved
        val pool = profile.servers.filter {
            it.isSmartAutoCandidate(tsubasaAutoAllowed()) && !protocolDisabled(it) && !container.appPlatform.underMaintenance(it)
        }
        if (pool.isEmpty()) return null
        val measured = measureLatencies(pool)
        return container.appPlatform.smartAuto.rank(pool, measured, network).firstNotNullOfOrNull { item ->
            pool.firstOrNull { it.id == item.id }
                ?.takeIf { measured[it.id] != null || !ServerPinger.silenceMeansDown(it) }
        }
    }

    /** The next mobile server after [failed] carried nothing under allowlists; null when none is left. */
    private suspend fun advanceAllowlist(failed: TunnelServer, network: Network?, requireRunning: Boolean): TunnelServer? {
        val generation = if (requireRunning) serviceCommands.connectionGeneration ?: return null else null
        allowlistLadder.tried(failed.id, failed.smartProtocol())
        if (allowlistLadder.exhausted()) {
            AppLogger.w(LOG_TAG, "Allowlists: no mobile server carried traffic; giving up for now")
            return null
        }
        val profile = runCatching { readPreparedProfile() }.getOrNull() ?: return null
        val target = allowlistTarget(profile, failed, network) ?: run {
            AppLogger.w(LOG_TAG, "Allowlists: no other mobile server to try")
            return null
        }
        val accepted = !requireRunning || connectionMutex.withLock {
            generation != null && serviceCommands.permitsAutomaticConnection(generation) &&
                coreRunning && currentServer?.id == failed.id && currentNetwork == network
        }
        if (!accepted) return null
        allowlistLadder.climbed()
        pendingAutoFallback = null
        container.secureStore.put(SecureFileStore.SELECTED_SERVER, target.id.encodeToByteArray())
        automaticTargetServerId = target.id
        container.appPlatform.smartAuto.reportSwitch(
            SmartSwitch(failed.id, failed.smartProtocol(), target.id, target.smartProtocol(),
                if (lastWhitelistMode == WhitelistMode.ACTIVE) SmartSwitchReason.ALLOWLIST_NEXT else SmartSwitchReason.PROTOCOL_FAILED),
        )
        AppLogger.i(LOG_TAG, "Allowlists: ${failed.smartProtocol()} server carries nothing; trying ${target.smartProtocol()}")
        telemetry.record { it.recovery(RecoveryAction.FAILOVER) }
        nextAttemptCause = AttemptCause.FAILOVER
        return target
    }

    private fun readSecureString(key: String): String? {
        val bytes = runCatching { container.secureStore.get(key) }.getOrNull() ?: return null
        return try {
            bytes.decodeToString()
        } finally {
            bytes.fill(0)
        }
    }

    private fun onNetworkAvailable(network: Network) {
        if (destroyed.get()) return
        if (sharingHost != null) sharingHostWake.trySend(Unit)
        if (sharingGuest != null) {
            sharingGuestWake.trySend(Unit)
            return
        }
        // Capability updates repeat this callback; only a newly usable network is an event.
        if (telemetryNetworks.add(network)) {
            val type = telemetryNetworkType(networkMonitor.reportedCapabilities(network))
            telemetry.record { it.network(type, NetworkState.AVAILABLE) }
        }
        serviceCommands.connectionGeneration?.let { networkEvents.trySend(it) }
    }

    private fun onNetworkLost(network: Network) {
        if (destroyed.get()) return
        if (sharingHost != null) sharingHostWake.trySend(Unit)
        if (sharingGuest != null) {
            sharingGuestWake.trySend(Unit)
            return
        }
        if (telemetryNetworks.remove(network)) {
            telemetry.record { it.network(NetworkType.UNKNOWN, NetworkState.LOST) }
        }
        serviceCommands.connectionGeneration?.let { networkEvents.trySend(it) }
    }

    private fun hasActiveTunnelHealthMonitor(): Boolean =
        smartAutoLiveRuntime != null || autoHealingJob?.isActive == true

    private fun effectiveCurrentNetworkHealthy(): Boolean =
        currentNetworkHealthy && (
            !coreRunning ||
                connectionJob?.isActive == true ||
                reconnectJob?.isActive == true ||
                hasActiveTunnelHealthMonitor()
        )

    private fun requestValidationLossHealthCheck(network: Network) {
        if (validationLossCheckedNetwork == network) return
        val now = SystemClock.elapsedRealtime()
        if (lastValidationLossWakeAtMs > 0L && now - lastValidationLossWakeAtMs < VALIDATION_LOSS_PROBE_COOLDOWN_MS) return
        validationLossCheckedNetwork = network
        lastValidationLossWakeAtMs = now
        smartAutoLiveRuntime?.checkSoon()
        if (autoHealingJob?.isActive == true) {
            lastFreezeSuspectedAtMs = now
            autoHealingWake.trySend(Unit)
        }
    }

    private fun onCurrentTunnelUnhealthy(network: Network) {
        if (currentNetwork != network || !coreRunning || destroyed.get()) return
        val wasHealthy = currentNetworkHealthy
        currentNetworkHealthy = false
        if (wasHealthy && !networkMonitor.isValidated(network)) {
            handleUnderlyingNetworkChange()
        }
    }

    private fun canCheckNetworkBinding(): Boolean =
        (coreRunning || (handoverServer != null && VpnStateStore.state.value.state == VpnConnectionState.RECONNECTING)) &&
            !lockdownActive && connectionJob?.isActive != true &&
            reconnectJob?.isActive != true && !networkChanges.hasPendingHandover()

    /** A lost Wi-Fi callback can leave an apparently connected VPN pinned to a dead network. */
    private fun recoverLostNetwork(waking: Boolean) {
        if (destroyed.get() || sharingGuest != null || !canCheckNetworkBinding()) return
        val generation = serviceCommands.connectionGeneration ?: return
        if (!serviceCommands.permitsAutomaticConnection(generation)) return
        try {
            if (networkBindingCheck.needsRecovery(SystemClock.elapsedRealtime(), currentNetwork, coreBoundNetwork, waking)) {
                handleUnderlyingNetworkChange(recoveryGeneration = generation)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: RuntimeException) {
            // A transient system service error must not terminate the stats or wake observer.
            AppLogger.w(LOG_TAG, "Network binding check failed: ${error.javaClass.simpleName}")
        }
    }

    @Synchronized
    private fun handleUnderlyingNetworkChange(recoveryGeneration: Long? = null) {
        if (sharingGuest != null || destroyed.get()) return
        val generation = serviceCommands.connectionGeneration ?: return
        if (!serviceCommands.permitsAutomaticConnection(generation)) return
        if (recoveryGeneration != null) {
            // A real callback or an explicit OFF/ON may have won during the system query.
            if (generation != recoveryGeneration || !canCheckNetworkBinding()) return
            AppLogger.i(LOG_TAG, "Rechecking stale VPN network binding")
        }
        val source = currentServer ?: connectingServer ?: handoverServer ?: return
        val activeCurrent = currentNetwork
        if (activeCurrent != null && validationLossCheckedNetwork == activeCurrent &&
            networkMonitor.isValidated(activeCurrent)
        ) {
            validationLossCheckedNetwork = null
        }
        val healthy = effectiveCurrentNetworkHealthy()
        val preferred = networkMonitor.activeNetwork(current = activeCurrent, currentHealthy = healthy)
        val returningToRegular = preferred != null && shouldReturnToRegularNetwork(preferred)
        val selected = if (source.networkRequirement == TunnelNetworkRequirement.ANY) preferred else networkMonitor.activeNetwork(
            requirement = source.networkRequirement,
            current = activeCurrent,
            currentHealthy = healthy,
        )
        val selectedDns = selected?.takeIf { serverUsesPhysicalBootstrapDns(source) }
            ?.let { networkMonitor.bootstrapDnsServer(it, currentBootstrapDnsServer.takeIf { selected == activeCurrent }) }
        val inFlightConnect = reconnectJob?.isActive == true || connectionJob?.isActive == true
        val coreReadyOnCurrent = coreRunning && coreBoundNetwork == activeCurrent
        if (!returningToRegular && selected == activeCurrent && selectedDns == currentBootstrapDnsServer &&
            (coreReadyOnCurrent || inFlightConnect)) {
            networkChanges.cancelPendingDebounce()
            // A manually pinned relay may keep its cellular socket while the phone uses
            // Wi-Fi. Its previous carrier verdict no longer describes the user's network.
            if (coreReadyOnCurrent && activeCurrent != null && !inFlightConnect &&
                source.networkRequirement == TunnelNetworkRequirement.CELLULAR_ALLOWLIST
            ) {
                if (preferred != activeCurrent) {
                    mobileAutomationJob?.cancel()
                    mobileSwitchPolicy.resetCandidate()
                    lastWhitelistMode = WhitelistMode.UNKNOWN
                    container.whitelistDetector.onNetworkChanged(preferred)
                    VpnStateStore.update(coreOwner) { it.copy(whitelistMode = WhitelistMode.UNKNOWN) }
                } else if (mobileAutomationJob?.isActive != true) {
                    startMobileServerAutomation()
                }
            }
            if (coreReadyOnCurrent && healthy && activeCurrent != null &&
                !networkMonitor.isValidated(activeCurrent) &&
                networkMonitor.hasValidatedAlternative(source.networkRequirement, excluding = activeCurrent)
            ) {
                requestValidationLossHealthCheck(activeCurrent)
            }
            return
        }
        val previousStillUsable = coreReadyOnCurrent &&
            !inFlightConnect &&
            pendingRegularNetwork == null &&
            !networkChanges.isExecuting() &&
            currentNetworkHealthy &&
            activeCurrent != null &&
            networkMonitor.isUsable(activeCurrent)
        val debounceMs = if (previousStillUsable) NETWORK_HANDOVER_DEBOUNCE_MS else 0L
        val target = networkHandoverTarget(selected, preferred, returningToRegular)
        val revision = networkChanges.begin(
            generation,
            NetworkChangeTarget(target, selectedDns, returningToRegular),
            immediate = debounceMs == 0L,
        ) ?: return
        handoverServer = source
        VpnStateStore.invalidateMeasurements(coreOwner)
        if (VpnStateStore.state.value.repair == RepairState.TESTING) hotSwitchJob?.cancel()
        if (debounceMs == 0L) {
            // The full SmartAuto startup is a connectionJob, unlike a legacy reconnectJob.
            // Cancel both before waiting for the connection lock held by their preparation.
            connectionJob?.cancel()
            serviceCommands.interruptReconnect(generation)
        }
        fun stillRequiresHandover(): Boolean {
            val s = currentServer ?: connectingServer ?: handoverServer ?: return false
            val cur = currentNetwork
            val h = effectiveCurrentNetworkHealthy()
            val pref = networkMonitor.activeNetwork(current = cur, currentHealthy = h)
            if (pref != null && shouldReturnToRegularNetwork(pref)) return true
            val sel = if (s.networkRequirement == TunnelNetworkRequirement.ANY) pref else
                networkMonitor.activeNetwork(s.networkRequirement, current = cur, currentHealthy = h)
            val selDns = sel?.takeIf { serverUsesPhysicalBootstrapDns(s) }
                ?.let { networkMonitor.bootstrapDnsServer(it, currentBootstrapDnsServer.takeIf { sel == cur }) }
            return !(sel == cur && selDns == currentBootstrapDnsServer && coreRunning && coreBoundNetwork == cur)
        }
        val change = serviceScope.launch(start = CoroutineStart.LAZY) {
            if (debounceMs > 0L) {
                delay(debounceMs)
                if (!networkChanges.current(revision) || sharingGuest != null || !serviceCommands.permitsAutomaticConnection(generation)) return@launch
                if (!stillRequiresHandover()) {
                    networkChanges.cancelPendingDebounce(revision)
                    return@launch
                }
                if (!networkChanges.commitDebounce(revision)) return@launch
                connectionJob?.cancel()
                serviceCommands.interruptReconnect(generation)
            }
            if (!networkChanges.current(revision) || sharingGuest != null || !serviceCommands.permitsAutomaticConnection(generation)) return@launch
            connectionMutex.withLock {
                if (destroyed.get() || !networkChanges.current(revision) || !serviceCommands.permitsAutomaticConnection(generation)) return@withLock
                val server = currentServer ?: connectingServer ?: handoverServer ?: return@withLock
                val lockedCurrent = currentNetwork
                val lockedHealthy = effectiveCurrentNetworkHealthy()
                fun retireNetworkRuntime() {
                    cancelManualHotSwitch()
                    smartAutoLiveRuntime?.close()
                    smartAutoLiveRuntime = null
                    serviceRouteRuntime?.close()
                    serviceRouteRuntime = null
                }
                val preferredNetwork = networkMonitor.activeNetwork(current = lockedCurrent, currentHealthy = lockedHealthy)
                if (preferredNetwork != null && shouldReturnToRegularNetwork(preferredNetwork)) {
                    if (pendingRegularNetwork != preferredNetwork || connectionJob?.isActive != true) {
                        retireNetworkRuntime()
                        pendingRegularNetwork = preferredNetwork
                        mobileAutomationJob?.cancel()
                        smartLadder.reset()
                        allowlistLadder.reset()
                        mobileSwitchPolicy.reset()
                        allowlistOverride = false
                        allowlistOffSource = null
                        allowlistHold = null
                        lastWhitelistMode = WhitelistMode.INACTIVE
                        container.whitelistDetector.onNetworkChanged(preferredNetwork)
                        VpnStateStore.update(coreOwner) { it.copy(whitelistMode = WhitelistMode.UNKNOWN) }
                        pendingAutoFallback = null
                        automaticRollbackServerId = null
                        automaticTargetServerId = null
                        leaveCellularOnlyServer(server, preferredNetwork, revision)
                    }
                    return@withLock
                }
                val replacement = if (server.networkRequirement == TunnelNetworkRequirement.ANY) preferredNetwork else networkMonitor.activeNetwork(
                    requirement = server.networkRequirement,
                    current = lockedCurrent,
                    currentHealthy = lockedHealthy,
                )
                val replacementDns = replacement?.takeIf { serverUsesPhysicalBootstrapDns(server) }
                    ?.let { networkMonitor.bootstrapDnsServer(it, currentBootstrapDnsServer.takeIf { replacement == lockedCurrent }) }
                if (replacement == lockedCurrent && replacementDns == currentBootstrapDnsServer &&
                    coreRunning && coreBoundNetwork == lockedCurrent
                ) {
                    return@withLock
                }
                val samePhysicalNetwork = replacement != null && replacement == lockedCurrent && replacement == coreBoundNetwork
                val dnsChanged = replacementDns != currentBootstrapDnsServer
                if (samePhysicalNetwork && coreRunning && currentEngineRequest != null) {
                    if (currentEngine?.kind == TunnelEngineKind.LEVIK_TSUBASA && !dnsChanged) {
                        val notified = runCatching {
                            currentEngine?.onNetworkChanged(coreOwner, currentPreparedSession) == true
                        }.getOrDefault(false)
                        if (notified) {
                            notifyCurrentEnginePowerState(currentEngine, currentPreparedSession, replacement)
                            tunnelHealthPolicy.onUnderlyingNetworkChanged(SystemClock.elapsedRealtime())
                            telemetry.record { it.network(networkType(replacement), NetworkState.CHANGED) }
                            return@withLock
                        }
                    }
                    AppLogger.i(
                        LOG_TAG,
                        "Underlying network changed, triggering reconnect " +
                            "(sameNet=true, transport=${networkType(replacement).name}, " +
                            "validated=${networkMonitor.isValidated(replacement)}, dnsChanged=$dnsChanged)",
                    )
                    tunnelHealthPolicy.onUnderlyingNetworkChanged(SystemClock.elapsedRealtime())
                    telemetry.record { it.network(networkType(replacement), NetworkState.CHANGED) }
                    scheduleReconnectLocked(
                        cause = AttemptCause.NETWORK_CHANGE,
                        debounceMs = 0L,
                        revision = revision,
                    )
                    return@withLock
                }
                if (tunInterface != null || handoverTun.get() != null) {
                    val accepted = setUnderlyingNetworks(if (replacement == null) emptyArray() else arrayOf(replacement))
                    if (!accepted && replacement != null) {
                        AppLogger.w(LOG_TAG, "Android rejected VPN network change")
                        return@withLock
                    }
                }
                retireNetworkRuntime()
                trafficCheckJob?.cancel()
                mobileAutomationJob?.cancel()
                autoHealingJob?.cancel()
                currentNetwork = replacement
                container.whitelistDetector.onNetworkChanged(replacement)
                VpnStateStore.update(coreOwner) {
                    it.copy(state = VpnConnectionState.RECONNECTING, whitelistMode = WhitelistMode.UNKNOWN)
                        .checked(if (replacement == null) InternetCheck.OFFLINE else InternetCheck.UNKNOWN)
                }
                currentBootstrapDnsServer = replacementDns
                currentNetworkHealthy = true
                validationLossCheckedNetwork = null
                lastValidationLossWakeAtMs = 0L
                underlyingNetwork.set(replacement)
                tunnelHealthPolicy.onUnderlyingNetworkChanged(SystemClock.elapsedRealtime())
                smartLadder.reset()
                allowlistLadder.reset()
                mobileSwitchPolicy.reset()
                allowlistOverride = false
                allowlistOffSource = null
                lastWhitelistMode = WhitelistMode.UNKNOWN
                if (replacement != null) {
                    AppLogger.i(
                        LOG_TAG,
                        "Underlying network changed, triggering reconnect " +
                            "(sameNet=false, transport=${networkType(replacement).name}, " +
                            "validated=${networkMonitor.isValidated(replacement)}, dnsChanged=$dnsChanged)",
                    )
                    telemetry.record { it.network(networkType(replacement), NetworkState.CHANGED) }
                    // A live pool can contain native sidecars whose sockets belong to the
                    // old network even after a manual selection. Rebuild them with the core.
                    if (!coreRunning || currentEngineRequest == null || smartAutoNativeProbes.isNotEmpty() ||
                        container.settings.automaticServer.value && server.isSmartAutoCandidate(tsubasaAutoAllowed())) {
                        reconnectMeasuredNetwork(generation, revision)
                        return@withLock
                    }
                    if (moveToNetworkWinner(server, replacement)) return@withLock
                    scheduleReconnectLocked(
                        cause = AttemptCause.NETWORK_CHANGE,
                        debounceMs = 0L,
                        revision = revision,
                    )
                    return@withLock
                }
                val otherNetwork = preferredNetwork
                    ?.takeIf { server.networkRequirement != TunnelNetworkRequirement.ANY }
                if (otherNetwork != null) {
                    leaveCellularOnlyServer(server, otherNetwork, revision)
                    return@withLock
                }
                VpnStateStore.update(coreOwner) { state ->
                    state.copy(
                        state = VpnConnectionState.RECONNECTING,
                        downloadBytesPerSecond = 0,
                        uploadBytesPerSecond = 0,
                    )
                }
                showForeground(VpnConnectionState.RECONNECTING, currentServerName)
            }
        }
        trackNetworkChange(revision, change, keepAwake = debounceMs == 0L)
        change.start()
    }

    /** Cover the gap between a network callback and connect() taking its own timed lock. */
    private fun trackNetworkChange(revision: Long, job: Job, keepAwake: Boolean = true) {
        if (keepAwake) {
            acquireTransitionWakeLock()
            // A superseded lazy job can be cancelled before its body ever runs.
            job.invokeOnCompletion { releaseTransitionWakeLock() }
        }
        networkChanges.track(revision, job)
    }

    /** Retain the old TUN as a traffic barrier while the new physical network is measured. */
    private fun reconnectMeasuredNetwork(generation: Long, revision: Long) {
        nextAttemptCause = AttemptCause.NETWORK_CHANGE
        pendingAutoFallback = null
        reconnectJob?.cancel()
        connectionJob?.cancel()
        val reconnect = serviceScope.launch(start = CoroutineStart.LAZY) {
            var target: RequiredConnectionTarget? = null
            connectionMutex.withLock {
                if (!networkChanges.current(revision) || !serviceCommands.permitsAutomaticConnection(generation)) return@launch
                val physical = currentNetwork
                val source = currentServer ?: connectingServer ?: handoverServer
                if (physical != null && source?.isSmartAutoCandidate(tsubasaAutoAllowed()) == true && container.settings.automaticServer.value) {
                    val profile = readPreparedProfile()
                    if (currentSubscriptionId == null || currentSubscriptionId == profile.subscriptionId) {
                        val policy = serviceRouteConfig?.policy ?: container.repository.activeServiceRoutes.value ?: profile.serviceRoutes
                        val pool = networkHandoverCandidates(profile.servers, policy, tsubasaAutoAllowed())
                            .filterNot { container.appPlatform.isProtocolDisabled(it, physical) || container.appPlatform.underMaintenance(it) }
                        container.appPlatform.smartAuto.handoverWinner(pool, physical)?.let { id ->
                            target = RequiredConnectionTarget(profile.subscriptionId, id)
                            pool.firstOrNull { it.id == id }?.let { chosen ->
                                AppLogger.i(LOG_TAG, "Smart Auto: new physical network starts with ${chosen.smartProtocol()}")
                            }
                        }
                    }
                    coroutineContext.ensureActive()
                    if (!networkChanges.current(revision) ||
                        networkMonitor.activeNetwork(source.networkRequirement, current = physical, currentHealthy = true) != physical
                    ) return@launch
                }
            }
            stopConnection(stopService = false, preserveNetworkMonitoring = true)
            coroutineContext.ensureActive()
            if (networkChanges.current(revision) && serviceCommands.permitsAutomaticConnection(generation) &&
                (target == null || container.settings.automaticServer.value)) connect(required = target)
        }
        connectionJob = reconnect
        serviceCommands.trackReconnect(generation, reconnect)
        trackNetworkChange(revision, reconnect)
        reconnect.start()
    }

    private fun shouldReturnToRegularNetwork(network: Network): Boolean {
        if ((currentServer ?: connectingServer ?: handoverServer)?.isMobileServer() != true) return false
        val automatic = container.settings.automaticServer.value
        val cellular = networkMonitor.isCellular(network)
        return shouldReturnFromMobileServer(
            currentServerIsMobile = true,
            preferredNetworkIsCellular = cellular,
            preferredNetworkIsValidated = networkMonitor.isValidated(network),
            automaticServer = automatic,
            returnPending = !automatic && !cellular && readSecureString(SecureFileStore.ALLOWLIST_RETURN_SERVER) != null,
        )
    }

    /**
     * A validated Wi-Fi network can take over an automatic mobile session even while the relay
     * retains cellular. Also recovers a mobile-only server when cellular disappears entirely.
     * The previous regular server takes over, else Smart Auto's best.
     */
    private fun leaveCellularOnlyServer(current: TunnelServer, network: Network, revision: Long) {
        reconnectJob?.cancel()
        connectionJob?.cancel()
        val handover = serviceScope.launch(start = CoroutineStart.LAZY) {
            val generation = serviceCommands.connectionGeneration
            var handedOff = false
            try {
                if (generation == null) return@launch
                val validatedHandover = pendingRegularNetwork == network
                val profile = runCatching { readPreparedProfile() }.getOrNull()
                val target = profile?.let {
                    returnTarget(it, readSecureString(SecureFileStore.ALLOWLIST_RETURN_SERVER), network)
                }
                coroutineContext.ensureActive()
                if (!serviceCommands.permitsAutomaticConnection(generation)) return@launch
                if (networkMonitor.activeNetwork(current = currentNetwork, currentHealthy = effectiveCurrentNetworkHealthy()) != network ||
                    (validatedHandover && !shouldReturnToRegularNetwork(network))
                ) {
                    if (pendingRegularNetwork == network) pendingRegularNetwork = null
                    if (validatedHandover) {
                        // Wi-Fi vanished during ranking; the retained mobile carrier is still needed.
                        startMobileServerAutomation()
                        handleUnderlyingNetworkChange()
                    }
                    return@launch
                }
                if (target == null) {
                    AppLogger.w(LOG_TAG, "Mobile data is gone and no regular server can take over")
                    VpnStateStore.set(
                        coreOwner,
                        VpnSnapshot(
                            state = VpnConnectionState.ERROR,
                            failure = VpnFailure.NETWORK_REQUIREMENT,
                        ),
                    )
                    stopConnection(stopService = false, preserveError = true)
                    val enteredLockdown = enterKillSwitchLockdown(null)
                    endTelemetryAfterFailure(enteredLockdown, "cellular_required")
                    if (!enteredLockdown) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    return@launch
                }
                container.secureStore.put(SecureFileStore.SELECTED_SERVER, target.id.encodeToByteArray())
                container.appPlatform.smartAuto.reportSwitch(
                    SmartSwitch(current.id, current.smartProtocol(), target.id, target.smartProtocol(), SmartSwitchReason.ALLOWLIST_OFF),
                )
                AppLogger.i(LOG_TAG, "Leaving mobile server for the preferred physical network")
                nextAttemptCause = AttemptCause.NETWORK_CHANGE
                stopConnection(stopService = false, preserveNetworkMonitoring = true)
                handedOff = true
                if (networkChanges.current(revision)) connect()
            } finally {
                if (!handedOff && pendingRegularNetwork == network) {
                    pendingRegularNetwork = null
                    if (generation != null && !destroyed.get() && coreRunning && currentServer?.id == current.id &&
                        serviceCommands.permitsAutomaticConnection(generation) &&
                        mobileAutomationJob?.isActive != true
                    ) {
                        startMobileServerAutomation()
                    }
                }
            }
        }
        connectionJob = handover
        serviceCommands.connectionGeneration?.let { serviceCommands.trackReconnect(it, handover) }
        trackNetworkChange(revision, handover)
        handover.start()
    }

    /**
     * Smart Auto: a network where another server carried traffic last time
     * reconnects straight to it, without measuring every server first.
     */
    private fun moveToNetworkWinner(current: TunnelServer, network: Network): Boolean {
        val tsubasaAuto = tsubasaAutoAllowed()
        if (!container.settings.automaticServer.value || !current.isSmartAutoCandidate(tsubasaAuto)) return false
        val smartAuto = container.appPlatform.smartAuto
        val winnerId = smartAuto.lastWinner(network)?.takeIf { it != current.id } ?: return false
        val profile = runCatching { readPreparedProfile() }.getOrNull() ?: return false
        val winner = profile.servers.firstOrNull { it.id == winnerId }
            ?.takeIf { it.isSmartAutoCandidate(tsubasaAuto) && !container.appPlatform.isProtocolDisabled(it, network) && !container.appPlatform.underMaintenance(it) }
            ?: return false
        pendingAutoFallback = null
        container.secureStore.put(SecureFileStore.SELECTED_SERVER, winner.id.encodeToByteArray())
        smartAuto.reportSwitch(
            SmartSwitch(current.id, current.smartProtocol(), winner.id, winner.smartProtocol(), SmartSwitchReason.NETWORK_WINNER),
        )
        AppLogger.i(LOG_TAG, "Smart Auto: ${winner.smartProtocol()} carried traffic on this network last time; reconnecting there")
        nextAttemptCause = AttemptCause.NETWORK_CHANGE
        reconnectJob?.cancel()
        connectionJob?.cancel()
        connectionJob = serviceScope.launch {
            stopConnection(stopService = false)
            connect()
        }
        return true
    }

    private fun scheduleReconnect(cause: AttemptCause) {
        if (sharingGuest != null) return
        val generation = serviceCommands.connectionGeneration ?: return
        if (destroyed.get()) return
        serviceScope.launch {
            connectionMutex.withLock {
                if (destroyed.get() || sharingGuest != null || !serviceCommands.permitsAutomaticConnection(generation)) return@withLock
                scheduleReconnectLocked(cause)
            }
        }
    }

    private fun scheduleReconnectLocked(
        cause: AttemptCause,
        debounceMs: Long = RECONNECT_DEBOUNCE_MS,
        revision: Long? = null,
    ) {
        if (sharingGuest != null) return
        val generation = serviceCommands.connectionGeneration ?: return
        if (!serviceCommands.permitsAutomaticConnection(generation)) return
        reconnectJob?.cancel()
        val reconnect = serviceScope.launch(start = CoroutineStart.LAZY) {
            if (debounceMs > 0L) delay(debounceMs)
            if (revision != null && !networkChanges.current(revision)) return@launch
            connectionMutex.withLock {
                if (destroyed.get() || !serviceCommands.permitsAutomaticConnection(generation)) return@withLock
                if (revision != null && !networkChanges.current(revision)) return@withLock
                if (currentNetwork == null || (revision == null && networkChanges.hasPendingHandover())) return@withLock
                if (!coreRunning && tunInterface == null) return@withLock
                val originalRequest = currentEngineRequest ?: return@withLock
                val engine = currentEngine ?: return@withLock
                val originalServer = currentServer ?: return@withLock
                if (protocolDisabled(originalServer)) return@withLock
                val previousPrepared = currentPreparedSession
                val previousExpiryJob = profileExpiryJob
                val previousProfileDeadline = activeProfileDeadline
                VpnStateStore.update(coreOwner) {
                    it.copy(state = VpnConnectionState.RECONNECTING)
                }
                showForeground(VpnConnectionState.RECONNECTING, currentServerName)
                telemetry.record { it.attempt(originalServer.name, originalServer.telemetryProtocol(), cause) }
                val progress = AttemptProgress(AttemptStage.CORE, "core_start_failed")
                try {
                    val refreshedProfile = if (originalServer.engine == TunnelEngineKind.LEVIK_RELAY) {
                        progress.reach(AttemptStage.PROFILE, "relay_access_refresh")
                        container.repository.prepareRelayConnection(requireNotNull(currentSubscriptionId))
                    } else null
                    val latestTsubasaServer = if (originalServer.engine == TunnelEngineKind.LEVIK_TSUBASA) {
                        resolveActiveTsubasaServerForReconnect(
                            inMemoryProfile = container.repository.tunnelProfile.value,
                            readPersistedProfile = { runCatching { readPreparedProfile() }.getOrNull() },
                            subscriptionId = currentSubscriptionId,
                            serverId = originalServer.id,
                        ) ?: throw TunnelEngineFailureException("tsubasa_revoked")
                    } else null
                    val server = latestTsubasaServer
                        ?: refreshedProfile?.servers?.firstOrNull {
                            it.id == originalServer.id && it.engine == TunnelEngineKind.LEVIK_RELAY
                        }
                        ?: if (refreshedProfile == null) originalServer else error("Selected relay server is unavailable")
                    val request = when (originalRequest) {
                        is TunnelEngineRequest.Relay -> {
                            val replacement = requireNotNull(server.relayConfig)
                            require(relayCredentialHasSameBinding(originalRequest.config, replacement)) {
                                "Relay credential binding changed"
                            }
                            originalRequest.copy(config = replacement, allowInteractiveVkAuth = false)
                        }
                        is TunnelEngineRequest.Tsubasa -> {
                            val replacement = requireNotNull(server.tsubasaConfig) {
                                "Tsubasa server configuration is unavailable"
                            }
                            originalRequest.copy(config = replacement)
                        }
                        else -> originalRequest
                    }
                    val relayCredentialRenewed = originalRequest is TunnelEngineRequest.Relay &&
                        request is TunnelEngineRequest.Relay &&
                        relayCredentialExtendsAccess(originalRequest.config, request.config)
                    val relayDeadline = if (request is TunnelEngineRequest.Relay) {
                        if (relayCredentialRenewed) {
                            val expiry = listOfNotNull(
                                refreshedProfile?.subscriptionExpiresAt,
                                request.config.bootstrap.expiresAt,
                            ).minOf { Instant.parse(it) }
                            MonotonicCredentialDeadline.create(expiry, Instant.now(), SystemClock.elapsedRealtime())
                        } else previousProfileDeadline
                    } else null
                    if (request is TunnelEngineRequest.Relay) checkConnectionDeadline(relayDeadline)
                    currentServer = server
                    currentEngineRequest = request
                    yandexRefreshJob?.cancel()
                    yandexRefreshJob = null
                    relayEntitlementWatchdogJob?.cancel()
                    relayEntitlementWatchdogJob = null
                    autoHealingJob?.cancel()
                    autoHealingJob = null
                    serviceRouteRuntime?.close()
                    serviceRouteRuntime = null
                    smartAutoLiveRuntime?.close()
                    smartAutoLiveRuntime = null
                    engine.stop(coreOwner, previousPrepared, coreLease)
                    coreRunning = false
                    coreBoundNetwork = null
                    coreLease = null
                    currentPreparedSession = null
                    if (relayCredentialRenewed) {
                        // The old transport is closed. Its queued expiry must not tear down
                        // a fresh credential while VK login waits for the new admission.
                        previousExpiryJob?.cancel()
                        if (profileExpiryJob === previousExpiryJob) profileExpiryJob = null
                    }
                    check(!destroyed.get()) { "VPN service was destroyed during reconnect" }
                    progress.reach(AttemptStage.TUN, "unreachable")
                    val network = currentNetwork
                        ?: throw NetworkSetupException("No usable underlying network")
                    enforceNetworkRequirement(server, network)
                    underlyingNetwork.set(network)
                    val bootstrapDnsServer = resolveBootstrapDnsServer(
                        server,
                        network,
                        allowAutomaticStartupCandidate = false,
                    )
                    currentBootstrapDnsServer = bootstrapDnsServer
                    progress.reach(startStage(server), "core_start_failed")
                    val engineAttempt = Any()
                    val prepared = engine.prepare(
                        owner = coreOwner,
                        request = request,
                        environment = TunnelEngineEnvironment(
                            network = network,
                            protector = fileDescriptorProtector(network, server),
                            tsubasaPath = turboPathFactory(network, server, engineAttempt),
                            tsubasaTransport = tsubasaTransport(network, server),
                            dnsServer = bootstrapDnsServer,
                            unboundSocketProtector = { fd -> protectUnboundTunnelSocket(fd, ::protect) },
                            terminalFailureHandler = { code -> onTunnelEngineTerminalFailure(code, engineAttempt) },
                        ),
                    )
                    val acceptedPrepared = lifecycleGate.withLock {
                        if (destroyed.get() || !coroutineContext.isActive || !serviceCommands.permitsConnection(generation)) {
                            false
                        } else {
                            currentPreparedSession = prepared
                            currentEngineAttempt = engineAttempt
                            true
                        }
                    }
                    if (!acceptedPrepared) {
                        runCatching { engine.stop(coreOwner, prepared) }
                        coroutineContext.ensureActive()
                        return@withLock
                    }
                    progress.reach(AttemptStage.TUN, "tun_failed")
                    val previousTun = tunInterface
                        ?: throw NetworkSetupException("VPN interface is unavailable")
                    val previousTunPlan = previousPrepared?.tunPlan ?: when (request) {
                        is TunnelEngineRequest.Xray -> request.tunPlan
                        is TunnelEngineRequest.Relay -> request.tunPlan
                        is TunnelEngineRequest.Yandex -> request.tunPlan
                        is TunnelEngineRequest.Socks -> request.tunPlan
                        is TunnelEngineRequest.Game -> request.tunPlan
                    }
                    val activeTun = if (prepared.tunPlan == previousTunPlan) {
                        previousTun
                    } else {
                        val replacement = establishTun(
                            serverName = server.name,
                            tunPlan = prepared.tunPlan,
                            gamePackages = gamePackagesFor(server),
                        )
                        val acceptedReplacement = lifecycleGate.withLock {
                            if (destroyed.get()) {
                                false
                            } else {
                                tunInterface = replacement
                                true
                            }
                        }
                        if (!acceptedReplacement) {
                            runCatching { replacement.close() }
                            return@withLock
                        }
                        runCatching { previousTun.close() }
                        replacement
                    }
                    if (!setUnderlyingNetworks(arrayOf(network))) {
                        throw NetworkSetupException(
                            "Unable to bind the VPN to its underlying network",
                        )
                    }
                    progress.reach(startStage(server), "core_start_failed")
                    coreLease = engine.start(
                        owner = coreOwner,
                        prepared = prepared,
                        tun = AndroidTunnelFileDescriptorHandle(activeTun),
                    )
                    coroutineContext.ensureActive()
                    if (request is TunnelEngineRequest.Relay) checkConnectionDeadline(relayDeadline)
                    synchronized(this@LevikVpnService) {
                        currentBootstrapDnsServer = bootstrapDnsServer
                        coreBoundNetwork = network
                        coreRunning = true
                    }
                    notifyCurrentEnginePowerState(engine, prepared, network)
                    startHotSwitchOwner(network, generation)
                    startServiceRouteRuntime()
                    startSmartAutoLive(network, generation)
                    tunnelHealthPolicy.onTunnelStarted(SystemClock.elapsedRealtime())
                    relayDeadline?.let(::scheduleProfileExpiry)
                    if (request is TunnelEngineRequest.Yandex) {
                        val config = request.config
                        scheduleProfileExpiry(MonotonicCredentialDeadline.create(
                            Instant.ofEpochSecond(config.expiresAt),
                            Instant.now(), SystemClock.elapsedRealtime(),
                        ))
                        admittedYandexAuth = config.bootstrap?.providerAuth
                    }
                    val published = lifecycleGate.withLock {
                        if (destroyed.get() || !serviceCommands.permitsConnection(generation)) return@withLock false
                        lastWhitelistMode = container.whitelistDetector.cachedMode(network)
                        VpnStateStore.update(coreOwner) {
                            it.copy(state = VpnConnectionState.CONNECTED, failure = null, whitelistMode = lastWhitelistMode)
                                .checked(if (server.engine == TunnelEngineKind.LEVIK_GAME) InternetCheck.UNKNOWN else InternetCheck.CHECKING)
                        }
                        // The reconnect cancelled the health probes; without them a tunnel
                        // that dies later stays up until the user reconnects by hand.
                        startAutoHealing()
                        startRelayEntitlementWatchdog(server, prepared)
                        startYandexRefresh(prepared)
                        showForeground(VpnConnectionState.CONNECTED, currentServerName)
                        true
                    }
                    if (!published) {
                        stopCoreAndTun()
                        return@withLock
                    }
                    if (server.engine == TunnelEngineKind.LEVIK_TSUBASA) {
                        recordTsubasaTelemetry(engine, prepared, started = true)
                    }
                    telemetry.record { it.connected() }
                    telemetry.flushSoon()
                    AppLogger.i(LOG_TAG, "VPN successfully reconnected")
                    startMobileServerAutomation()
                    // A new network may block what worked on the old one, and a reconnect
                    // after failed probes must prove the server carries traffic again.
                    startTrafficCheck(server, network)
                } catch (error: Throwable) {
                    coreRunning = false
                    coreBoundNetwork = null
                    // A blocking native call can report an I/O failure instead of cancellation.
                    // A superseded attempt must not tear down the new handover's listener or TUN.
                    if (error is CancellationException || !coroutineContext.isActive) {
                        engine.stop(coreOwner, currentPreparedSession, coreLease)
                        coreLease = null
                        currentPreparedSession = null
                        coroutineContext.ensureActive()
                        throw error
                    }
                    if (revision != null && networkChanges.current(revision) &&
                        serviceCommands.permitsAutomaticConnection(generation) && handoverServer != null &&
                        (error is NetworkSetupException || error is java.io.IOException) &&
                        !networkMonitor.isUsable(currentNetwork)
                    ) {
                        retainHandoverTun()
                        stopCoreAndTun()
                        waitForReplacementNetwork(generation)
                        return@withLock
                    }
                    networkMonitor.stop(releaseCellular = false)
                    statsJob?.cancel()
                    statsJob = null
                    autoHealingJob?.cancel()
                    autoHealingJob = null
                    yandexRefreshJob?.cancel()
                    yandexRefreshJob = null
                    relayEntitlementWatchdogJob?.cancel()
                    relayEntitlementWatchdogJob = null
                    stopCoreAndTun()
                    coroutineContext.ensureActive()
                    if (!serviceCommands.permitsConnection(generation)) return@withLock
                    AppLogger.e(LOG_TAG, "VPN reconnect failed", error)
                    val (failedStage, failedCode) = progress.failure(error)
                    telemetry.record { it.attemptFailed(failedStage, failedCode) }
                    val detail = if (error is ApiException) {
                        relayAccessFailureDetail(error)
                    } else if (error is TunnelEngineFailureException) {
                        relayFailureDetail(error.code)
                    } else {
                        error.message?.takeIf { it.isNotBlank() }?.take(MAX_FAILURE_DETAIL_LENGTH)
                    }
                    VpnStateStore.update(coreOwner) {
                        it.copy(
                            state = VpnConnectionState.ERROR,
                            failure = when (error) {
                                is TunnelNetworkRequirementException ->
                                    VpnFailure.NETWORK_REQUIREMENT
                                is TunnelEngineUnavailableException -> VpnFailure.CORE_UNAVAILABLE
                                is TunnelEngineFailureException -> classifyTunnelEngineFailure(error.code)
                                else -> VpnFailure.NETWORK
                            },
                            failureDetail = detail,
                        )
                    }
                    val enteredLockdown = enterKillSwitchLockdownLocked(detail)
                    endTelemetryAfterFailure(enteredLockdown, failedCode)
                    if (!enteredLockdown) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        reconnectJob = reconnect
        serviceCommands.trackReconnect(generation, reconnect)
        if (revision != null) trackNetworkChange(revision, reconnect)
        reconnect.start()
    }

    private fun scheduleProfileExpiry(deadline: MonotonicCredentialDeadline) {
        profileExpiryJob?.cancel()
        activeProfileDeadline = deadline
        profileExpiryJob = serviceScope.launch {
            while (true) {
                val remainingMs = deadline.remainingMillis(SystemClock.elapsedRealtime())
                if (remainingMs <= 0L) break
                awaitElapsedRealtime(
                    durationMs = remainingMs,
                    interactive = container.powerState.interactive,
                    deviceIdle = container.powerState.deviceIdle,
                )
            }
            profileExpiryJob = null
            activeProfileDeadline = null
            admittedYandexAuth = null
            AppLogger.w(LOG_TAG, "Connection authorization expired, tearing down tunnel")
            if (currentEngine?.kind == TunnelEngineKind.LEVIK_TSUBASA && coreRunning && telemetry.active) {
                withTimeoutOrNull(FINAL_TSUBASA_SAMPLE_TIMEOUT_MS) {
                    recordTsubasaTelemetry(currentEngine, currentPreparedSession)
                }
            }
            VpnStateStore.set(
                coreOwner,
                VpnSnapshot(
                    state = VpnConnectionState.ERROR,
                    failure = VpnFailure.INVALID_PROFILE,
                ),
            )
            stopConnection(stopService = false, preserveError = true)
            runCatching { container.trafficHistoryStore.flush() }
            val enteredLockdown = enterKillSwitchLockdown(null)
            endTelemetryAfterFailure(enteredLockdown, "auth_deadline")
            if (!enteredLockdown) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun startYandexRefresh(prepared: PreparedTunnelEngineSession) {
        yandexRefreshJob?.cancel()
        yandexRefreshJob = null
        if (currentEngine?.kind != TunnelEngineKind.LEVIK_YANDEX) return
        yandexRefreshJob = serviceScope.launch {
            var attempted = false
            while (true) {
                val before = connectionMutex.withLock {
                    if (!coreRunning || currentPreparedSession !== prepared) return@launch
                    activeProfileDeadline ?: return@launch
                }
                val refreshDelay = yandexAuthRefreshDelayMillis(
                    before.remainingMillis(SystemClock.elapsedRealtime()), attempted,
                ) ?: return@launch
                awaitElapsedRealtime(
                    durationMs = refreshDelay,
                    interactive = container.powerState.interactive,
                    deviceIdle = container.powerState.deviceIdle,
                )
                if (before.isExpired(SystemClock.elapsedRealtime())) return@launch
                attempted = true
                val snapshot = connectionMutex.withLock {
                    if (!coreRunning || currentPreparedSession !== prepared) return@launch
                    YandexRefreshSnapshot(
                        currentServer ?: return@launch,
                        currentNetwork ?: return@launch,
                        currentSubscriptionId ?: return@launch,
                        currentEngine as? YandexRefreshableTunnelEngineAdapter ?: return@launch,
                    )
                }
                try {
                    val originalConfig = requireNotNull(snapshot.server.yandexConfig)
                    val original = originalConfig.bootstrap
                    val profile = if (originalConfig.telemost != null) {
                        container.repository.prepareTelemostTunnel(snapshot.subscriptionId, originalConfig.telemost.conferenceUrl, selectAfterPreparation = false)
                    } else {
                        val document = requireNotNull(original)
                        val auth = refreshYandexGuest(this@LevikVpnService, document.documentUrl, snapshot.network)
                        if (auth == null) {
                            AppLogger.w(LOG_TAG, "Yandex guest refresh unavailable; original deadline remains active")
                            continue
                        }
                        val stillCurrent = connectionMutex.withLock {
                            coreRunning && currentPreparedSession === prepared && currentNetwork == snapshot.network
                        }
                        if (!stillCurrent) return@launch
                        container.repository.prepareYandexTunnel(snapshot.subscriptionId, document.documentUrl, auth, selectAfterPreparation = false)
                    }
                    val refreshedServer = profile.servers.single { it.engine == TunnelEngineKind.LEVIK_YANDEX }
                    val config = requireNotNull(refreshedServer.yandexConfig)
                    if (originalConfig.telemost != null && config.expiresAt <= originalConfig.expiresAt + 30) return@launch
                    val refreshMode = yandexProfileRefreshMode(originalConfig, config)
                    if (refreshMode == YandexProfileRefreshMode.REJECT) {
                        requestRelayFailClosed(VpnFailure.INVALID_PROFILE, getString(R.string.relay_entitlement_revoked))
                        return@launch
                    }
                    val canRefresh = connectionMutex.withLock {
                        if (!coreRunning || currentPreparedSession !== prepared) return@withLock false
                        // Keep the verified server credential for a concurrent reconnect even
                        // if its network callback cancels this coroutine during the helper ACK.
                        // The old local expiry stays in force until the helper confirms admission.
                        currentServer = refreshedServer
                        currentEngineRequest = (currentEngineRequest as? TunnelEngineRequest.Yandex)?.copy(config = config)
                        if (refreshMode == YandexProfileRefreshMode.RECONNECT) scheduleReconnectLocked(AttemptCause.RECONNECT)
                        true
                    }
                    if (!canRefresh) return@launch
                    if (refreshMode == YandexProfileRefreshMode.RECONNECT) {
                        AppLogger.i(LOG_TAG, "Yandex session key renewed; reconnecting inside the VPN interface")
                        return@launch
                    }
                    if (!snapshot.adapter.refresh(coreOwner, prepared, config)) continue
                    val updated = connectionMutex.withLock {
                        if (!coreRunning || currentPreparedSession !== prepared) {
                            return@withLock false
                        }
                        scheduleProfileExpiry(MonotonicCredentialDeadline.create(
                            Instant.ofEpochSecond(config.expiresAt),
                            Instant.now(), SystemClock.elapsedRealtime(),
                        ))
                        admittedYandexAuth = config.bootstrap?.providerAuth
                        true
                    }
                    if (!updated) continue
                    AppLogger.i(LOG_TAG, "Yandex authorization refreshed and admitted by the active tunnel")
                    // No further extension is possible near subscription expiry.
                    if (requireNotNull(config.bootstrap).providerAuth.validUntil <= requireNotNull(original).providerAuth.validUntil + 30) return@launch
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    val phase = when (error) {
                        is com.leviknet.vpn.core.network.ApiException.Network -> "api_network"
                        is com.leviknet.vpn.core.network.ApiException.Rejected -> "api_rejected"
                        is com.leviknet.vpn.core.network.ApiException.Unauthorized -> "api_session"
                        else -> "profile_validation"
                    }
                    AppLogger.w(LOG_TAG, "Yandex authorization refresh unavailable ($phase); original deadline remains active")
                }
            }
        }
    }

    private data class YandexRefreshSnapshot(
        val server: TunnelServer,
        val network: Network,
        val subscriptionId: String,
        val adapter: YandexRefreshableTunnelEngineAdapter,
    )

    private fun checkConnectionDeadline(deadline: MonotonicCredentialDeadline?) {
        if (deadline?.isExpired(SystemClock.elapsedRealtime()) == true) {
            throw TunnelEngineFailureException("relay_credential_expired")
        }
    }

    private fun startRelayEntitlementWatchdog(
        server: TunnelServer,
        prepared: PreparedTunnelEngineSession,
    ) {
        relayEntitlementWatchdogJob?.cancel()
        relayEntitlementWatchdogJob = null
        if (server.engine !in DOCUMENT_RELAY_ENGINES) {
            return
        }
        relayEntitlementWatchdogJob = serviceScope.launch {
            val subscriptionId = currentSubscriptionId
            if (subscriptionId == null) {
                requestRelayFailClosed(
                    VpnFailure.INVALID_PROFILE,
                    getString(R.string.relay_entitlement_revoked),
                )
                return@launch
            }
            while (true) {
                val waitMs = if (server.engine == TunnelEngineKind.LEVIK_RELAY) {
                    val remaining = connectionMutex.withLock {
                        if (!coreRunning || currentPreparedSession !== prepared) null
                        else activeProfileDeadline?.remainingMillis(SystemClock.elapsedRealtime())
                    }
                    when {
                        remaining == null -> RELAY_ENTITLEMENT_WATCHDOG_INTERVAL_MS
                        relayCredentialRenewalDue(remaining) -> RELAY_RENEWAL_RETRY_INTERVAL_MS
                        else -> minOf(
                            RELAY_ENTITLEMENT_WATCHDOG_INTERVAL_MS,
                            (remaining - RELAY_RENEWAL_WAKE_LEAD_MS).coerceAtLeast(RELAY_RENEWAL_RETRY_INTERVAL_MS),
                        )
                    }
                } else {
                    RELAY_ENTITLEMENT_WATCHDOG_INTERVAL_MS
                }
                awaitElapsedRealtime(
                    durationMs = waitMs,
                    interactive = container.powerState.interactive,
                    deviceIdle = container.powerState.deviceIdle,
                )
                val stillCurrent = connectionMutex.withLock {
                    coreRunning &&
                        currentEngine?.kind in DOCUMENT_RELAY_ENGINES &&
                        currentPreparedSession === prepared
                }
                if (!stillCurrent) return@launch
                if (refreshRelayEntitlementActive(subscriptionId, server.engine) == false) {
                    requestRelayFailClosed(
                        VpnFailure.INVALID_PROFILE,
                        getString(R.string.relay_entitlement_revoked),
                    )
                    return@launch
                }
                if (server.engine != TunnelEngineKind.LEVIK_RELAY) continue
                val deadline = connectionMutex.withLock {
                    if (!coreRunning || currentPreparedSession !== prepared) return@launch
                    activeProfileDeadline
                } ?: continue
                if (!relayCredentialRenewalDue(deadline.remainingMillis(SystemClock.elapsedRealtime()))) continue
                try {
                    // Renew while the admitted tunnel still carries API traffic. The original
                    // monotonic deadline remains in force until the new token is admitted.
                    val profile = container.repository.prepareRelayConnection(subscriptionId, forceRefresh = true)
                    val renewed = profile.servers.firstOrNull {
                        it.id == server.id && it.engine == TunnelEngineKind.LEVIK_RELAY
                    } ?: error("Selected relay server is unavailable")
                    val originalConfig = requireNotNull(server.relayConfig)
                    val renewedConfig = requireNotNull(renewed.relayConfig)
                    if (!relayCredentialHasSameBinding(originalConfig, renewedConfig)) {
                        requestRelayFailClosed(VpnFailure.INVALID_PROFILE, getString(R.string.relay_entitlement_revoked))
                        return@launch
                    }
                    if (!relayCredentialExtendsAccess(originalConfig, renewedConfig)) continue
                    val scheduled = connectionMutex.withLock {
                        if (!coreRunning || currentPreparedSession !== prepared) return@withLock false
                        // Reconnect reloads the verified cache and keeps the same selected node.
                        // Do not extend activeProfileDeadline before the native handshake succeeds.
                        scheduleReconnectLocked(AttemptCause.RECONNECT)
                        true
                    }
                    if (scheduled) {
                        AppLogger.i(LOG_TAG, "Relay access renewed; reconnecting with current authorization")
                        return@launch
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: ApiException.Unauthorized) {
                    requestRelayFailClosed(VpnFailure.INVALID_PROFILE, getString(R.string.relay_entitlement_revoked))
                    return@launch
                } catch (error: Throwable) {
                    if (isRelayAccessDenied(error)) {
                        requestRelayFailClosed(VpnFailure.INVALID_PROFILE, getString(R.string.relay_entitlement_revoked))
                        return@launch
                    }
                    AppLogger.w(LOG_TAG, "Relay access refresh unavailable; original deadline remains active")
                }
            }
        }
    }

    /** Null means the authoritative account check was temporarily unavailable. */
    private suspend fun refreshRelayEntitlementActive(subscriptionId: String, engine: TunnelEngineKind): Boolean? = try {
        val now = Instant.now()
        val subscription = container.repository.refreshAccount().subscriptions
            .firstOrNull { it.uuid == subscriptionId }
        subscription?.isActiveAt(now) == true &&
            (if (engine == TunnelEngineKind.LEVIK_YANDEX) subscription.capabilities.yandexRelay
            else subscription.capabilities.whitelistRelay)
    } catch (error: CancellationException) {
        throw error
    } catch (_: ApiException.Unauthorized) {
        false
    } catch (_: Throwable) {
        null
    }

    private fun onTunnelEngineTerminalFailure(code: String, engineAttempt: Any) {
        if (!code.matches(Regex("^[a-z0-9_]{1,96}$"))) return
        if (code.startsWith("tsubasa_")) {
            AppLogger.w(LOG_TAG, "Tsubasa core host terminated with stable code: $code")
            handleTsubasaTerminalFailure(code, engineAttempt)
            return
        }
        AppLogger.w(LOG_TAG, "Relay engine terminated with stable code: $code")
        val failure = if (code == "relay_credential_expired") {
            VpnFailure.INVALID_PROFILE
        } else {
            VpnFailure.NETWORK
        }
        requestRelayFailClosed(failure, relayFailureDetail(code), engineAttempt)
    }

    private fun handleTsubasaTerminalFailure(code: String, engineAttempt: Any) {
        val generation = serviceCommands.connectionGeneration ?: return
        serviceScope.launch {
            connectionMutex.withLock {
                if (!serviceCommands.permitsAutomaticConnection(generation) ||
                    currentEngineAttempt !== engineAttempt ||
                    !coreRunning || currentEngine?.kind != TunnelEngineKind.LEVIK_TSUBASA
                ) {
                    return@withLock
                }
                recordTsubasaTelemetry(currentEngine, currentPreparedSession, failed = true)
                telemetry.record { it.attemptFailed(AttemptStage.CORE, code) }
                val terminalPolicyOrAuth = code in setOf(
                    "tsubasa_revoked",
                    "tsubasa_credential_expired",
                    "tsubasa_module_denied",
                    "tsubasa_denied_by_policy",
                    "tsubasa_module_unavailable",
                    "tsubasa_module_disabled",
                    "tsubasa_incompatible_with_apk",
                    "tsubasa_unsupported_abi",
                    "tsubasa_service_routes_unsupported",
                )
                if (!terminalPolicyOrAuth && container.settings.autoHealingEnabled.value) {
                    // Single controlled reconnect lets CoreHostClient quarantine a crashed candidate
                    // and fall back to the previous verified / built-in module without leaking traffic.
                    scheduleReconnectLocked(AttemptCause.RECONNECT, debounceMs = RECONNECT_DEBOUNCE_MS)
                    return@withLock
                }
                val failure = classifyTunnelEngineFailure(code)
                val detail = relayFailureDetail(code)
                reconnectJob?.cancel()
                reconnectJob = null
                statsJob?.cancel()
                statsJob = null
                profileExpiryJob?.cancel()
                profileExpiryJob = null
                activeProfileDeadline = null
                autoHealingJob?.cancel()
                autoHealingJob = null
                networkMonitor.stop(releaseCellular = false)
                VpnStateStore.set(
                    coreOwner,
                    VpnSnapshot(
                        state = VpnConnectionState.ERROR,
                        engine = currentServer?.engine,
                        serverId = currentServer?.id,
                        serverName = currentServerName,
                        serverCountryCode = currentServer?.countryCode,
                        effectiveRoutingProfile = currentServer?.effectiveRoutingProfile(container.settings.routingPreset.value)
                            ?: EffectiveRoutingProfile.USER_SELECTED,
                        failure = failure,
                        failureDetail = detail.take(MAX_FAILURE_DETAIL_LENGTH),
                    ),
                )
                stopCoreAndTun()
                val enteredLockdown = enterKillSwitchLockdownLocked(detail)
                endTelemetryAfterFailure(enteredLockdown, code)
                if (!enteredLockdown) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun requestRelayFailClosed(
        failure: VpnFailure,
        detail: String,
        expectedEngineAttempt: Any? = null,
    ) {
        val generation = serviceCommands.connectionGeneration ?: return
        serviceScope.launch {
            connectionMutex.withLock {
                if (!serviceCommands.permitsAutomaticConnection(generation) ||
                    (expectedEngineAttempt != null && currentEngineAttempt !== expectedEngineAttempt) ||
                    !coreRunning || currentEngine?.kind !in DOCUMENT_RELAY_ENGINES
                ) {
                    return@withLock
                }
                reconnectJob?.cancel()
                reconnectJob = null
                statsJob?.cancel()
                statsJob = null
                profileExpiryJob?.cancel()
                profileExpiryJob = null
                activeProfileDeadline = null
                admittedYandexAuth = null
                autoHealingJob?.cancel()
                autoHealingJob = null
                yandexRefreshJob?.cancel()
                yandexRefreshJob = null
                relayEntitlementWatchdogJob?.cancel()
                relayEntitlementWatchdogJob = null
                networkMonitor.stop(releaseCellular = false)
                VpnStateStore.set(
                    coreOwner,
                    VpnSnapshot(
                        state = VpnConnectionState.ERROR,
                        engine = currentServer?.engine,
                        serverId = currentServer?.id,
                        serverName = currentServerName,
                        serverCountryCode = currentServer?.countryCode,
                        effectiveRoutingProfile = currentServer?.effectiveRoutingProfile(container.settings.routingPreset.value)
                            ?: EffectiveRoutingProfile.USER_SELECTED,
                        failure = failure,
                        failureDetail = detail.take(MAX_FAILURE_DETAIL_LENGTH),
                    ),
                )
                stopCoreAndTun()
                val enteredLockdown = enterKillSwitchLockdownLocked(detail)
                endTelemetryAfterFailure(enteredLockdown, "relay_terminal")
                if (!enteredLockdown) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun relayFailureDetail(code: String): String = when (code) {
        "relay_credential_expired" -> getString(R.string.relay_credential_expired)
        "relay_vk_auth_required" -> getString(R.string.relay_auth_required)
        "relay_vk_auth_timeout" -> getString(R.string.relay_auth_timeout)
        "relay_vk_auth_cancelled" -> getString(R.string.relay_auth_cancelled)
        "relay_vk_auth_failed", "relay_vk_auth_network_unavailable" -> getString(R.string.relay_auth_failed)
        "relay_native_missing", "relay_process_start_failed" ->
            getString(R.string.relay_native_unavailable)
        "game_no_apps" -> getString(R.string.game_no_apps)
        "game_native_missing" -> getString(R.string.game_native_unavailable)
        "tsubasa_service_routes_unsupported" -> getString(R.string.rules_routes_unsupported)
        "tsubasa_credential_expired", "tsubasa_revoked" -> getString(R.string.tsubasa_credential_expired)
        "tsubasa_native_missing", "tsubasa_load_failed", "tsubasa_self_test_failed",
        "tsubasa_module_denied", "tsubasa_denied_by_policy", "tsubasa_module_unavailable",
        "tsubasa_module_disabled", "tsubasa_incompatible_with_apk",
        "tsubasa_unsupported_abi", "tsubasa_core_unavailable",
        -> getString(R.string.tsubasa_core_unavailable)
        else -> when {
            code.startsWith("game_") -> getString(R.string.game_runtime_stopped)
            code.startsWith("tsubasa_") -> getString(R.string.tsubasa_runtime_stopped)
            else -> getString(R.string.relay_runtime_stopped)
        }
    }

    private fun tsubasaAutoAllowed(): Boolean =
        container.appPlatform.tsubasaSmartAutoEnabled() && serviceRouteConfig == null

    private suspend fun recordTsubasaTelemetry(
        engine: TunnelEngineAdapter?,
        prepared: PreparedTunnelEngineSession?,
        started: Boolean = false,
        verified: Boolean = false,
        failed: Boolean = false,
    ) {
        if (!telemetry.active) return
        val snapshot = runCatching { engine?.tsubasaTelemetry(coreOwner, prepared) }.getOrNull() ?: return
        if (engine !== currentEngine || prepared !== currentPreparedSession) return
        val stage = when {
            verified -> TsubasaTelemetryStage.VERIFIED
            failed -> TsubasaTelemetryStage.FAILED
            started && snapshot.usedFallback -> TsubasaTelemetryStage.ROLLED_BACK
            else -> TsubasaTelemetryStage.STARTED
        }
        telemetry.recordTsubasa(snapshot.toTelemetry(stage), sampleOnly = !started && !verified && !failed)
    }

    private suspend fun notifyCorePathVerified(server: TunnelServer) {
        val engine = currentEngine ?: return
        val prepared = currentPreparedSession ?: return
        runCatching { engine.onPathVerified(coreOwner, prepared) }
        if (server.engine == TunnelEngineKind.LEVIK_TSUBASA) {
            recordTsubasaTelemetry(engine, prepared, verified = true)
        }
    }

    private fun relayAccessFailureDetail(error: ApiException): String = getString(when (error) {
        is ApiException.Network -> R.string.problem_network_body
        is ApiException.Unauthorized -> R.string.problem_session_body
        is ApiException.Rejected -> if (error.retryable) R.string.problem_service_body else R.string.relay_entitlement_revoked
        else -> R.string.profile_unavailable
    })

    /**
     * Engages the app-level Kill Switch: re-establishes the TUN and routes every
     * non-local packet into a blackhole so nothing leaks while the tunnel is down.
     * Must not be called while holding [connectionMutex]; the Locked variant is
     * for callers that already hold it.
     */
    private suspend fun enterKillSwitchLockdown(failureDetail: String?): Boolean =
        connectionMutex.withLock {
            if (destroyed.get()) return@withLock false
            enterKillSwitchLockdownLocked(failureDetail)
        }

    private suspend fun enterKillSwitchLockdownLocked(failureDetail: String?): Boolean {
        if (lockdownActive) return true
        if (!container.settings.killSwitchEnabled.value) return false
        acquireTransitionWakeLock()
        return try {
            stopCoreAndTun()
            val dnsProvider = DnsProvider.CLOUDFLARE
            val request = TunnelEngineRequest.Xray(
                configFactory = XrayConfigFactory { tunFileDescriptor ->
                    XrayConfigBuilder(container.json, geminiAppRouting = geminiAppRouting(this@LevikVpnService)).buildKillSwitchConfig(tunFileDescriptor)
                },
                tunPlan = xrayTunPlan(
                    primaryDns = dnsProvider.primaryIpv4,
                    secondaryDns = dnsProvider.secondaryIpv4,
                    ipv6Enabled = true,
                ),
            )
            val engine = container.tunnelEngineRegistry.require(TunnelEngineKind.XRAY)
            val prepared = engine.prepare(
                owner = coreOwner,
                request = request,
                environment = TunnelEngineEnvironment(
                    network = null,
                    protector = TunnelFileDescriptorProtector { false },
                    dnsServer = null,
                    unboundSocketProtector = { false },
                ),
            )
            val acceptedPrepared = lifecycleGate.withLock {
                if (destroyed.get()) {
                    false
                } else {
                    currentEngineRequest = request
                    currentPreparedSession = prepared
                    currentEngine = engine
                    true
                }
            }
            if (!acceptedPrepared) {
                runCatching { engine.stop(coreOwner, prepared) }
                return false
            }
            val tun = establishTun(
                getString(R.string.vpn_kill_switch_session),
                prepared.tunPlan,
            )
            val acceptedTun = lifecycleGate.withLock {
                if (destroyed.get()) {
                    false
                } else {
                    tunInterface = tun
                    true
                }
            }
            if (!acceptedTun) {
                runCatching { tun.close() }
                return false
            }
            coreLease = engine.start(
                owner = coreOwner,
                prepared = prepared,
                tun = AndroidTunnelFileDescriptorHandle(tun),
            )
            coreBoundNetwork = null
            coreRunning = true
            lockdownActive = true
            networkMonitor.stop()
            VpnStateStore.set(
                coreOwner,
                VpnSnapshot(
                    state = VpnConnectionState.LOCKDOWN,
                    failureDetail = failureDetail,
                ),
            )
            showForeground(VpnConnectionState.LOCKDOWN, null)
            AppLogger.w(LOG_TAG, "Kill Switch lockdown engaged, non-local traffic is blocked")
            true
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            AppLogger.e(LOG_TAG, "Failed to engage Kill Switch lockdown", error)
            lockdownActive = false
            stopCoreAndTun()
            false
        } finally {
            releaseTransitionWakeLock()
        }
    }

    private fun startAutoHealing() {
        autoHealingJob?.cancel()
        autoHealingJob = null
        if (smartAutoLiveConfig != null && container.settings.automaticServer.value) return
        // Ordinary service routes own their exit health without restarting unrelated routes.
        if (serviceRouteConfig != null) return
        if (!container.settings.autoHealingEnabled.value) return
        // The probes run outside a Levik Game VPN (it holds only the games); the sidecar watches its paths.
        if (currentServer?.engine == TunnelEngineKind.LEVIK_GAME) return
        autoHealingJob = serviceScope.launch {
            var failedRounds = 0
            var steadyHealthyRounds = 0
            var lastObservedRxBytes = totalRxBytesForPassiveHealth
            var lastObservedTxBytes = totalTxBytesForPassiveHealth
            var lastHealthyProbeAtMs = 0L
            var consecutivePassiveSkips = 0
            while (coreRunning) {
                val metered = isNetworkMetered(currentNetwork)
                val normalWaitMs = autoHealingDelayMs(
                    failedRounds = failedRounds,
                    healthyRounds = steadyHealthyRounds,
                    metered = metered,
                )
                val screenOffSteady = failedRounds == 0 &&
                    !container.powerState.interactive.value &&
                    pendingAutoFallback == null
                val waitMs = if (screenOffSteady) maxOf(normalWaitMs, AUTO_HEALING_SCREEN_OFF_MAX_WAIT_MS) else normalWaitMs
                awaitDelayOrWake(
                    timeoutMs = waitMs,
                    wake = autoHealingWake,
                    interactive = container.powerState.interactive,
                    waitForInteractive = screenOffSteady,
                    minInteractiveDelayMs = if (screenOffSteady) autoHealingScreenOnMinDelayMs(normalWaitMs) else 0L,
                )
                if (!coreRunning) break
                if (VpnStateStore.state.value.hotSwitch?.phase == HotSwitchPhase.PREPARING || hotSwitchOwner?.certain == false) continue
                val beforeProbeMs = SystemClock.elapsedRealtime()
                val currentRxBytes = totalRxBytesForPassiveHealth
                val currentTxBytes = totalTxBytesForPassiveHealth
                val rxSinceLastCheck = (currentRxBytes - lastObservedRxBytes).coerceAtLeast(0L)
                val txSinceLastCheck = (currentTxBytes - lastObservedTxBytes).coerceAtLeast(0L)
                val passiveResult = evaluateAutoHealingPassiveHealth(
                    failedRounds = failedRounds,
                    pendingAutoFallback = pendingAutoFallback != null,
                    consecutiveActiveRxSkips = consecutivePassiveSkips,
                    rxSinceLastCheck = rxSinceLastCheck,
                    txSinceLastCheck = txSinceLastCheck,
                    lastRxProgressAtMs = lastRxProgressAtMs,
                    lastHealthyProbeAtMs = lastHealthyProbeAtMs,
                    lastFreezeSuspectedAtMs = lastFreezeSuspectedAtMs,
                    nowMs = beforeProbeMs,
                    networkValidated = currentNetwork?.let(networkMonitor::isValidated) == true,
                    steadyHealthyRounds = steadyHealthyRounds,
                    passiveWindowMs = AUTO_HEALING_PASSIVE_WINDOW_MS,
                    passiveMinRxBytes = AUTO_HEALING_PASSIVE_MIN_RX_BYTES,
                    maxActiveRxSkips = AUTO_HEALING_MAX_PASSIVE_SKIPS,
                )
                when (passiveResult) {
                    AutoHealingPassiveResult.PASSIVE_ACTIVE_RX -> {
                        lastObservedRxBytes = currentRxBytes
                        lastObservedTxBytes = currentTxBytes
                        consecutivePassiveSkips += 1
                        steadyHealthyRounds = nextAutoHealingSteadyHealthyRounds(steadyHealthyRounds, passiveResult)
                        continue
                    }
                    AutoHealingPassiveResult.PASSIVE_IDLE_ZERO_TX -> {
                        lastObservedRxBytes = currentRxBytes
                        lastObservedTxBytes = currentTxBytes
                        consecutivePassiveSkips = 0
                        steadyHealthyRounds = nextAutoHealingSteadyHealthyRounds(steadyHealthyRounds, passiveResult)
                        continue
                    }
                    AutoHealingPassiveResult.ACTIVE_PROBE_REQUIRED -> Unit
                }
                lastObservedRxBytes = currentRxBytes
                lastObservedTxBytes = currentTxBytes
                consecutivePassiveSkips = 0
                val checkedServer = currentServer
                val checkedNetwork = currentNetwork
                val checkedLease = coreLease
                val probe = checkConnectivity()
                if (checkedServer !== currentServer || checkedNetwork != currentNetwork || checkedLease != coreLease) continue
                // A tiny HTTP response cannot clear a failed download. Recheck only on a
                // transition out of a failure, never on every healthy background probe.
                if (probe.isAlive && failedRounds > 0 && checkedServer != null && checkedNetwork != null &&
                    trafficCheckJob?.isActive != true && VpnStateStore.state.value.internetCheck != InternetCheck.VERIFIED)
                    launchTrafficCheck(checkedServer, checkedNetwork, 0L, observeOnly = true)
                val nowMs = SystemClock.elapsedRealtime()
                val decision = tunnelHealthPolicy.evaluateProbe(probe.isAlive, nowMs)
                failedRounds = if (decision.assessment == TunnelHealthAssessment.DEGRADED) decision.consecutiveFailures else 0
                if (probe.isAlive) {
                    lastHealthyProbeAtMs = nowMs
                    steadyHealthyRounds = (steadyHealthyRounds + 1).coerceAtMost(10)
                } else if (decision.assessment != TunnelHealthAssessment.GRACE_PERIOD) {
                    steadyHealthyRounds = 0
                }
                when {
                    probe.isAlive -> telemetry.record { it.probeSucceeded() }
                    // Failures right after a network change are expected and not counted.
                    decision.assessment != TunnelHealthAssessment.GRACE_PERIOD -> telemetry.record {
                        it.probeFailed(probeTelemetryCodes(probe.observations.map(TunnelProbeObservation::failure)))
                    }
                }
                when (decision.assessment) {
                    TunnelHealthAssessment.HEALTHY -> {
                        currentNetworkHealthy = true
                        finalizePendingAutoFallback()
                    }
                    TunnelHealthAssessment.GRACE_PERIOD -> {
                        AppLogger.d(LOG_TAG, "Ignoring tunnel health failure during network grace period")
                    }
                    TunnelHealthAssessment.DEGRADED -> {
                        wakeAllowlistProbe()
                        if (decision.consecutiveFailures >= 2) currentNetwork?.let(::onCurrentTunnelUnhealthy)
                        AppLogger.w(
                            LOG_TAG,
                            "Auto-healing health check failed " +
                                "(${decision.consecutiveFailures}/$AUTO_HEALING_FAILURE_ROUNDS): " +
                                probe.failureSummary(),
                        )
                    }
                    TunnelHealthAssessment.UNHEALTHY -> {
                        if (checkedServer != null && checkedNetwork != null &&
                            VpnStateStore.state.value.internetCheck == InternetCheck.VERIFIED)
                            recordInternet(checkedServer, checkedNetwork, InternetCheck.UNKNOWN)
                        wakeAllowlistProbe()
                        currentNetwork?.let(::onCurrentTunnelUnhealthy)
                        AppLogger.w(
                            LOG_TAG,
                            "Tunnel health checks failed across all endpoints: ${probe.failureSummary()}",
                        )
                        if (rollbackPendingAutoFallback(nowMs)) continue
                        if (!tunnelHealthPolicy.canStartRecovery(nowMs)) {
                            AppLogger.w(LOG_TAG, "Auto-healing recovery suppressed by cooldown")
                            continue
                        }
                        val fallbackSuccess = tryAutoFallback(nowMs)
                        if (!fallbackSuccess) {
                            tunnelHealthPolicy.recordRecovery(nowMs)
                            AppLogger.w(LOG_TAG, "No validated fallback available; reconnecting current server")
                            telemetry.record { it.recovery(RecoveryAction.RECONNECT_SAME) }
                            scheduleReconnect(AttemptCause.RECONNECT)
                        }
                    }
                }
            }
        }
    }

    /**
     * Smart Auto, docs/app-platform.md "Smart Auto": a new automatic connection
     * on a regular server must carry real traffic. If it does not while the
     * phone's own network works, the protocol is noted as failing on this
     * network and the next rung of the ladder is tried. Startup checks for
     * a manual selection only update the status, without changing that selection.
     */
    private fun startTrafficCheck(server: TunnelServer, network: Network) {
        trafficCheckJob?.cancel()
        trafficCheckJob = null
        freezeDetector.reset()
        launchTrafficCheck(server, network, TRAFFIC_CHECK_DELAY_MS,
            observeOnly = serviceRouteConfig != null || !server.isMobileServer() && !container.settings.automaticServer.value)
    }

    /** The stats saw a tunnel that sends but hardly receives: check it the same way. */
    private fun onFreezeSuspected() {
        if (VpnStateStore.state.value.repair == RepairState.TESTING) return
        lastFreezeSuspectedAtMs = SystemClock.elapsedRealtime()
        autoHealingWake.trySend(Unit)
        smartAutoLiveRuntime?.let { live ->
            live.checkSoon()
            wakeAllowlistProbe()
            return
        }
        if (serviceRouteConfig != null) return
        if (trafficCheckJob?.isActive == true) return
        val server = currentServer ?: return
        val network = currentNetwork ?: return
        AppLogger.w(LOG_TAG, "Smart Auto: the tunnel sends but hardly receives; checking traffic")
        wakeAllowlistProbe()
        launchTrafficCheck(server, network, initialDelayMs = 0L)
    }

    private fun recordInternet(server: TunnelServer, network: Network, check: InternetCheck) {
        if (!coreRunning || currentServer !== server || currentNetwork != network || destroyed.get()) return
        val previous = VpnStateStore.state.value
        if (previous.state != VpnConnectionState.CONNECTED || previous.serverId != server.id ||
            previous.internetCheck == check || server.engine == TunnelEngineKind.LEVIK_GAME) return
        VpnStateStore.update(coreOwner) {
            if (it.state == VpnConnectionState.CONNECTED && it.serverId == server.id && currentNetwork == network) it.checked(check) else it
        }
        refreshConnectionNotification(server, network)
    }

    private fun refreshConnectionNotification(server: TunnelServer, network: Network) {
        serviceScope.launch(Dispatchers.Main.immediate) {
            if (coreRunning && currentServer === server && currentNetwork == network && !serviceCommands.isStopping &&
                VpnStateStore.state.value.state == VpnConnectionState.CONNECTED) showForeground(VpnConnectionState.CONNECTED, currentServerName)
        }
    }

    private fun launchTrafficCheck(server: TunnelServer, network: Network, initialDelayMs: Long, observeOnly: Boolean = false) {
        if (VpnStateStore.state.value.repair == RepairState.TESTING) return
        val allowlist = server.isMobileServer()
        if (server.engine == TunnelEngineKind.LEVIK_GAME) return
        // The user's own choice stays: a failed check only explains the block and feeds the history.
        val manual = !allowlist && !container.settings.automaticServer.value
        val blockedOnly = container.settings.routingPreset.value == RoutingPreset.BLOCKED_ONLY
        val smartAuto = container.appPlatform.smartAuto
        val lease = coreLease
        fun current() = coreRunning && currentServer === server && currentNetwork == network && coreLease == lease &&
            coreBoundNetwork == network && VpnStateStore.state.value.repair != RepairState.TESTING &&
            VpnStateStore.state.value.state == VpnConnectionState.CONNECTED && !serviceCommands.isStopping
        fun pending() = current() && VpnStateStore.state.value.internetCheck == InternetCheck.CHECKING
        recordInternet(server, network, InternetCheck.CHECKING)
        trafficCheckJob = serviceScope.launch {
            // Give Smart Auto's existing initial transfer first chance to verify the exit.
            val waitForLive = blockedOnly && initialDelayMs > 0L && smartAutoLiveRuntime != null
            delay(if (waitForLive) LIVE_CHECK_GRACE_MS else initialDelayMs)
            if (!pending()) return@launch
            val size = if (allowlist) TrafficCheckSize.ALLOWLIST else TrafficCheckSize.REGULAR
            val elapsedMs = if (blockedOnly) {
                // Anti-Block sends arbitrary sites directly. A private inbound has exactly
                // one possible exit and cannot mistake direct traffic for a working VPN.
                val candidate = smartAutoLiveConfig?.candidates?.firstOrNull { it.id == server.id }
                    ?: privateTrafficProbe?.candidates?.singleOrNull { it.id == server.id }
                if (candidate == null) {
                    recordInternet(server, network, InternetCheck.UNKNOWN)
                    return@launch
                }
                val targets = SmartRouteProber.targets(container.allowlistProbes.current())
                val started = SystemClock.elapsedRealtime()
                val passed = SmartRouteProber(listOf(candidate), targets = targets).use {
                    it.verifyData(server.id, size = size)
                }
                (SystemClock.elapsedRealtime() - started).takeIf { passed }
            } else {
                val vpn = awaitVpnNetwork(::vpnNetwork)
                if (!pending()) return@launch
                if (vpn == null) {
                    recordInternet(server, network, InternetCheck.UNKNOWN)
                    return@launch
                }
                smartAuto.checkTraffic(vpn, size)
            }
            coroutineContext.ensureActive()
            if (!pending()) return@launch
            if (blockedOnly || observeOnly || !allowlist && !server.isSmartAutoCandidate(tsubasaAutoAllowed())) {
                val result = when {
                    elapsedMs != null -> InternetCheck.VERIFIED
                    if (allowlist) smartAuto.mobilePhysicalWorks(network) else smartAuto.physicalWorks(network) -> InternetCheck.BLOCKED
                    !networkMonitor.isValidated(network) -> InternetCheck.OFFLINE
                    else -> InternetCheck.UNKNOWN
                }
                coroutineContext.ensureActive()
                if (pending()) {
                    recordInternet(server, network, result)
                    if (result == InternetCheck.VERIFIED) notifyCorePathVerified(server)
                }
                return@launch
            }
            val passed = elapsedMs != null
            val checkedNode = FavoriteNodes.nodeId(server)
            if (!allowlist && elapsedMs != null && checkedNode != null) {
                telemetry.record { it.trafficCheck(checkedNode, elapsedMs, ok = true) }
            }
            if (allowlist) {
                if (passed) recordInternet(server, network, InternetCheck.VERIFIED)
                telemetry.record { it.mobileTrafficCheck(checkedNode, server.telemetryProtocol(), elapsedMs) }
                onAllowlistTrafficChecked(server, network, passed)
                return@launch
            }
            if (passed) {
                currentNetworkHealthy = true
                allowlistOffSource = null
                freezeDetector.checkPassed()
                recordInternet(server, network, InternetCheck.VERIFIED)
                notifyCorePathVerified(server)
                smartAuto.recordSuccess(server, network, hotSwitchContexts[server.id])
                smartLadder.reset()
                tunnelHealthPolicy.markCandidateHealthy(server.id)
                AppLogger.i(LOG_TAG, "Smart Auto: traffic passes on ${server.smartProtocol()}")
                return@launch
            }
            if (!smartAuto.physicalWorks(network)) {
                if (!pending()) return@launch
                recordInternet(server, network, InternetCheck.OFFLINE)
                AppLogger.w(LOG_TAG, "Smart Auto: traffic check failed while the network itself is offline; ignored")
                onCurrentTunnelUnhealthy(network)
                return@launch
            }
            if (!pending()) return@launch
            recordInternet(server, network, InternetCheck.BLOCKED)
            // A failure counts as the check's deadline, docs/app-platform.md "Node quality".
            if (checkedNode != null) telemetry.record { it.trafficCheck(checkedNode, TrafficCheckSize.REGULAR.deadlineMs, ok = false) }
            if (!manual && returnAfterFalseAllowlistEnd(server, network)) return@launch
            if (networkMonitor.isCellular(network) && allowlistsActive(network)) {
                if (!current()) return@launch
                // Allowlists, not the protocol: every regular server fails here, a mobile one is next.
                AppLogger.w(LOG_TAG, "Smart Auto: no traffic under allowlists; probing to move to a mobile server")
                wakeAllowlistProbe()
                return@launch
            }
            coroutineContext.ensureActive()
            if (!current()) return@launch
            smartAuto.recordFailure(server, network)
            if (manual) {
                AppLogger.w(LOG_TAG, "Traffic check: the chosen server carries nothing on this network; kept, user told")
                return@launch
            }
            tunnelHealthPolicy.markCandidateFailed(server.id, SystemClock.elapsedRealtime())
            if (smartAutoLiveRuntime != null) { smartAutoLiveRuntime?.trafficFailed(server.id); return@launch }
            climbProtocolLadder(server, network)
        }.also { job ->
            job.invokeOnCompletion { error ->
                if (error != null && error !is CancellationException && pending()) {
                    recordInternet(server, network, InternetCheck.UNKNOWN)
                }
            }
        }
    }

    private suspend fun allowlistsActive(network: Network, forceRefresh: Boolean = true): Boolean =
        allowlistHeld(network) || try {
            container.whitelistDetector.detect(network, forceRefresh = forceRefresh) == WhitelistMode.ACTIVE
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            false
        }

    private suspend fun onAllowlistTrafficChecked(server: TunnelServer, network: Network, passed: Boolean) {
        val smartAuto = container.appPlatform.smartAuto
        if (passed) {
            freezeDetector.checkPassed()
            if (lastWhitelistMode == WhitelistMode.ACTIVE) smartAuto.recordAllowlistSuccess(server, network)
            tunnelHealthPolicy.markCandidateHealthy(server.id)
            AppLogger.i(LOG_TAG, "Allowlists: traffic passes on ${server.smartProtocol()}")
            return
        }
        if (!smartAuto.mobilePhysicalWorks(network)) {
            if (currentNetwork != network || currentServer !== server) return
            recordInternet(server, network, InternetCheck.OFFLINE)
            telemetry.record { it.mobileNetworkOffline() }
            AppLogger.w(LOG_TAG, "Allowlists: traffic check failed while the physical network is offline; waiting")
            return
        }
        if (currentNetwork != network || currentServer !== server) return
        recordInternet(server, network, InternetCheck.BLOCKED)
        // A manually pinned mobile server is checked for diagnostics, but keeps the user's selection.
        if (!allowlistSessionActive()) return
        val generation = serviceCommands.connectionGeneration ?: return
        if (!serviceCommands.permitsAutomaticConnection(generation) || !coreRunning ||
            currentServer?.id != server.id || currentNetwork != network
        ) return
        // The actual download is stronger evidence than the detector's site heuristic.
        // INACTIVE/UNKNOWN must not leave a dead mobile tunnel selected.
        wakeAllowlistProbe()
        smartAuto.recordAllowlistFailure(server, network)
        tunnelHealthPolicy.markCandidateFailed(server.id, SystemClock.elapsedRealtime())
        advanceAllowlist(server, network, requireRunning = true) ?: return
        connectionJob?.cancel()
        connectionJob = serviceScope.launch {
            stopConnection(stopService = false)
            connect()
        }
    }

    private suspend fun climbProtocolLadder(failed: TunnelServer, network: Network) {
        val smartAuto = container.appPlatform.smartAuto
        smartLadder.tried(failed.id, failed.smartProtocol())
        if (smartLadder.exhausted()) {
            AppLogger.w(LOG_TAG, "Smart Auto: no rung of the protocol ladder carried traffic; staying")
            return
        }
        val profile = runCatching { readPreparedProfile() }.getOrNull() ?: return
        val nowMs = SystemClock.elapsedRealtime()
        val pool = profile.servers.filter { server ->
            server.id != failed.id &&
                server.isSmartAutoCandidate(tsubasaAutoAllowed()) &&
                !container.appPlatform.isProtocolDisabled(server, network) &&
                !container.appPlatform.underMaintenance(server) &&
                tunnelHealthPolicy.isCandidateEligible(server.id, nowMs)
        }
        if (pool.isEmpty()) return
        val ranked = smartAuto.rank(pool, measureLatencies(pool), network)
        val next = SmartServerRanking.nextRung(ranked, smartLadder.protocols(), smartLadder.ids()) ?: return
        val accepted = connectionMutex.withLock {
            coreRunning && currentServer?.id == failed.id && container.settings.automaticServer.value
        }
        if (!accepted) return
        smartLadder.climbed()
        pendingAutoFallback = null
        container.secureStore.put(SecureFileStore.SELECTED_SERVER, next.id.encodeToByteArray())
        smartAuto.reportSwitch(
            SmartSwitch(
                failed.id,
                failed.smartProtocol(),
                next.id,
                next.protocol,
                if (next.protocol != failed.smartProtocol()) SmartSwitchReason.PROTOCOL_FAILED else SmartSwitchReason.SERVER_FAILED,
            ),
        )
        AppLogger.i(LOG_TAG, "Smart Auto: ${failed.smartProtocol()} carries no traffic here; trying ${next.protocol}")
        telemetry.record { it.recovery(RecoveryAction.FAILOVER) }
        nextAttemptCause = AttemptCause.FAILOVER
        connectionJob?.cancel()
        connectionJob = serviceScope.launch {
            stopConnection(stopService = false)
            connect()
        }
    }

    /** The fastest working ordinary Xray server for Levik Game's other traffic; null when there is none. */
    private suspend fun gameCarrier(profile: PreparedTunnelProfile, network: Network?): TunnelServer? {
        val pool = profile.servers.filter {
            it.engine == TunnelEngineKind.XRAY && it.isSmartAutoCandidate() &&
                !container.appPlatform.isProtocolDisabled(it, network) && !container.appPlatform.underMaintenance(it) &&
                // The Game configuration holds this one outbound: it cannot dial through another.
                "dialerProxy" !in it.outbound.toString()
        }
        if (pool.isEmpty()) {
            AppLogger.w(LOG_TAG, "Levik Game: the profile has no ordinary Xray server for the other game traffic")
            return null
        }
        val measured = measureLatencies(pool)
        val ranked = container.appPlatform.smartAuto.rank(pool, measured, network)
            .mapNotNull { item -> pool.firstOrNull { it.id == item.id } }
        // A ping that does not come back is not proof of a dead server: then the user's own
        // last ordinary server, else Smart Auto's best by history.
        val last = readSecureString(SecureFileStore.LAST_REGULAR_SERVER)?.let { id -> pool.firstOrNull { it.id == id } }
        AppLogger.i(LOG_TAG, "Levik Game: ${pool.size} ordinary servers, ${measured.values.count { it != null }} answered")
        return ranked.firstOrNull { measured[it.id] != null } ?: last ?: ranked.firstOrNull() ?: pool.first()
    }

    private suspend fun measureLatencies(servers: List<TunnelServer>): Map<String, Long?> = supervisorScope {
        servers.map { server ->
            async(Dispatchers.IO) { server.id to runCatching { ServerPinger.measure(server) }.getOrNull() }
        }.awaitAll().toMap()
    }

    @Suppress("DEPRECATION") // Snapshot all visible networks, as checkConnectivity does.
    private fun vpnNetwork(): Network? {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return null
        return manager.allNetworks.firstOrNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@firstOrNull false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || caps.ownerUid == Process.myUid() || caps.ownerUid == -1)
        }
    }

    /** [rollbackTo]: the server to return to should this fallback fail too, by default the current one. */
    private suspend fun tryAutoFallback(nowMs: Long, rollbackTo: String? = null): Boolean {
        if (!container.settings.autoFallbackServer.value) return false
        if (currentServer?.isMobileServer() == true) return false
        // Levik Game is a choice, never replaced by an ordinary server.
        if (currentServer?.engine == TunnelEngineKind.LEVIK_GAME) return false
        val profile = runCatching { readPreparedProfile() }.getOrNull() ?: return false
        if (profile.servers.size <= 1) return false

        val currentId = currentServer?.id ?: readSelectedServerId()
            ?: profile.servers.firstOrNull()?.id
            ?: return false
        val candidates = profile.servers.filter { server ->
            server.id != currentId &&
                server.isEligibleForAutomaticSelection() &&
                !server.isMobileServer() &&
                !protocolDisabled(server) &&
                !container.appPlatform.underMaintenance(server) &&
                tunnelHealthPolicy.isCandidateEligible(server.id, nowMs)
        }
        if (candidates.isEmpty()) return false

        AppLogger.i(LOG_TAG, "Current server seems stalled, testing ${candidates.size} fallback servers")
        val measured = measureLatencies(candidates)
        // Smart Auto's order (load, this network's protocol history), among servers that may be up.
        val targetServer = container.appPlatform.smartAuto.rank(candidates, measured, currentNetwork)
            .firstNotNullOfOrNull { ranked ->
                candidates.firstOrNull { it.id == ranked.id }
                    ?.takeIf { measured[it.id] != null || !ServerPinger.silenceMeansDown(it) }
            }
        if (targetServer == null) {
            AppLogger.w(LOG_TAG, "No fallback server passed the underlying-network reachability check")
            return false
        }

        pendingAutoFallback = PendingAutoFallback(
            sourceServerId = rollbackTo ?: currentId,
            targetServerId = targetServer.id,
        )
        tunnelHealthPolicy.markCandidateFailed(currentId, nowMs)
        tunnelHealthPolicy.recordRecovery(nowMs)
        AppLogger.i(LOG_TAG, "Auto-failover selected a reachable candidate; tunnel validation pending")
        telemetry.record { it.recovery(RecoveryAction.FAILOVER) }

        connectionJob?.cancel()
        connectionJob = serviceScope.launch {
            stopConnection(stopService = false)
            connect()
        }
        return true
    }

    private fun finalizePendingAutoFallback() {
        val pending = pendingAutoFallback ?: return
        if (currentServer?.id != pending.targetServerId) return
        runCatching {
            container.secureStore.put(
                SecureFileStore.SELECTED_SERVER,
                pending.targetServerId.encodeToByteArray(),
            )
        }.onSuccess {
            pendingAutoFallback = null
            tunnelHealthPolicy.markCandidateHealthy(pending.targetServerId)
            AppLogger.i(LOG_TAG, "Auto-failover tunnel validated; server selection committed")
        }.onFailure { error ->
            AppLogger.e(LOG_TAG, "Failed to persist validated auto-failover server", error)
        }
    }

    private suspend fun rollbackPendingAutoFallback(nowMs: Long): Boolean {
        val pending = pendingAutoFallback ?: return false
        if (currentServer?.id != pending.targetServerId) {
            pendingAutoFallback = null
            return false
        }
        pendingAutoFallback = null
        // The source failed a moment ago: going straight back to it kept phones on a dead
        // server for minutes. Another candidate first; the source only when none is left.
        if (tryAutoFallback(nowMs, rollbackTo = pending.sourceServerId)) return true
        tunnelHealthPolicy.markCandidateFailed(pending.targetServerId, nowMs)
        tunnelHealthPolicy.recordRecovery(nowMs)
        runCatching {
            container.secureStore.put(
                SecureFileStore.SELECTED_SERVER,
                pending.sourceServerId.encodeToByteArray(),
            )
        }.onFailure { error ->
            AppLogger.e(LOG_TAG, "Failed to restore server after auto-failover validation failure", error)
        }
        AppLogger.w(LOG_TAG, "Auto-failover candidate failed tunnel validation; rolling back")
        telemetry.record { it.recovery(RecoveryAction.ROLLBACK) }
        nextAttemptCause = AttemptCause.ROLLBACK
        connectionJob?.cancel()
        connectionJob = serviceScope.launch {
            stopConnection(stopService = false)
            connect()
        }
        return true
    }

    private suspend fun pauseConnection(minutes: Int, home: String? = null) = connectionMutex.withLock {
        networkChanges.reset()
        handoverServer = null
        runCatching { handoverTun.getAndSet(null)?.close() }
        telemetry.record { it.pause() }
        pendingAutoFallback = null
        tunnelHealthPolicy.reset()
        pauseJob?.cancel()
        connectionJob?.cancel()
        reconnectJob?.cancel()
        statsJob?.cancel()
        profileExpiryJob?.cancel()
        autoHealingJob?.cancel()
        yandexRefreshJob?.cancel()
        yandexRefreshJob = null
        relayEntitlementWatchdogJob?.cancel()
        relayEntitlementWatchdogJob = null
        trafficCheckJob?.cancel()
        trafficCheckJob = null
        lockdownActive = false
        networkMonitor.stop(releaseCellular = false)
        val serverNameBeforePause = currentServerName
        val serverBeforePause = currentServer
        if (currentEngine?.kind == TunnelEngineKind.LEVIK_TSUBASA && coreRunning && telemetry.active) {
            withTimeoutOrNull(FINAL_TSUBASA_SAMPLE_TIMEOUT_MS) {
                recordTsubasaTelemetry(currentEngine, currentPreparedSession)
            }
        }
        stopCoreAndTun()
        retireIdleEngineProcesses()

        val pauseDurationMs = minutes * 60_000L
        val pauseEndsAt = System.currentTimeMillis() + pauseDurationMs
        cancelPauseResumeAlarm()
        if (home == null) schedulePauseResumeAlarm(pauseDurationMs)
        container.settings.setPausedUntilMs(pauseEndsAt)

        val initialRemaining = (pauseDurationMs / 1000L)
        VpnStateStore.set(
            coreOwner,
            VpnSnapshot(
                state = VpnConnectionState.PAUSED,
                engine = serverBeforePause?.engine,
                serverId = serverBeforePause?.id,
                serverName = serverNameBeforePause,
                serverCountryCode = serverBeforePause?.countryCode,
                effectiveRoutingProfile = serverBeforePause?.effectiveRoutingProfile(container.settings.routingPreset.value)
                    ?: EffectiveRoutingProfile.USER_SELECTED,
                pausedRemainingSeconds = initialRemaining,
                pausedAtHome = home,
            ),
        )
        showForeground(
            VpnConnectionState.PAUSED,
            serverNameBeforePause,
            initialRemaining,
            serverBeforePause?.countryCode,
            home,
            pauseEndsAtMs = if (home == null) pauseEndsAt else 0L,
        )

        pauseJob = serviceScope.launch {
            if (home != null) {
                while (true) {
                    val remainingMs = (pauseEndsAt - System.currentTimeMillis()).coerceAtLeast(0L)
                    if (remainingMs <= 0L) break
                    withTimeoutOrNull(remainingMs) {
                        container.powerState.interactive.drop(1).first { it }
                    }
                }
            } else {
                while (true) {
                    val remainingMs = (pauseEndsAt - System.currentTimeMillis()).coerceAtLeast(0L)
                    if (remainingMs <= 0L) break
                    val remainingSeconds = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
                    if (container.appPlatform.foregroundState.value) {
                        VpnStateStore.update(coreOwner) {
                            it.copy(
                                state = VpnConnectionState.PAUSED,
                                serverName = serverNameBeforePause,
                                pausedRemainingSeconds = remainingSeconds,
                            )
                        }
                        delay(minOf(1_000L, remainingMs))
                    } else {
                        withTimeoutOrNull(remainingMs) {
                            container.appPlatform.foregroundState.first { it }
                        }
                    }
                }
            }
            AppLogger.i(LOG_TAG, "VPN pause expired, automatically resuming connection")
            cancelPauseResumeAlarm()
            container.settings.setPausedUntilMs(0L)
            pauseJob = null
            telemetry.record { it.unpause() }
            nextAttemptCause = AttemptCause.RESUME
            connectionJob?.cancel()
            connectionJob = serviceScope.launch {
                connect()
            }
        }
    }

    private suspend fun resumeConnection() {
        if (pauseJob != null) telemetry.record { it.unpause() }
        nextAttemptCause = AttemptCause.RESUME
        pauseJob?.cancel()
        pauseJob = null
        cancelPauseResumeAlarm()
        container.settings.setPausedUntilMs(0L)
        connectionJob?.cancel()
        connectionJob = serviceScope.launch {
            connect()
        }
    }

    // During network transitions the VPN may not yet be the default network.
    @Suppress("DEPRECATION") // Snapshot all visible networks to avoid probing physical egress.
    private suspend fun checkConnectivity(): TunnelProbeResult = withContext(Dispatchers.IO) {
        val manager = getSystemService(ConnectivityManager::class.java)
        val vpnNetwork = manager.allNetworks.firstOrNull { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } ?: return@withContext TunnelProbeResult(listOf(
            TunnelProbeObservation("vpn", success = false, failure = "network_unavailable"),
        ))
        val observations = mutableListOf<TunnelProbeObservation>()
        val relay = currentServer?.engine in DOCUMENT_RELAY_ENGINES
        // Probe the IP endpoint first on relay, avoiding a DNS lookup on the
        // common path while still retaining independent endpoint fallbacks.
        val endpoints = if (relay) HEALTH_CHECK_ENDPOINTS else HEALTH_CHECK_ENDPOINTS.shuffled()
        val timeoutMs = if (relay) RELAY_HEALTH_CHECK_TIMEOUT_MS else HEALTH_CHECK_TIMEOUT_MS
        for (endpoint in endpoints) {
            coroutineContext.ensureActive()
            val observation = probeEndpoint(vpnNetwork, endpoint, timeoutMs)
            coroutineContext.ensureActive()
            observations += observation
            if (observation.success) break
        }
        TunnelProbeResult(observations)
    }

    private fun probeEndpoint(
        network: Network,
        endpoint: HealthCheckEndpoint,
        timeoutMs: Int,
    ): TunnelProbeObservation {
        var connection: HttpURLConnection? = null
        return try {
            connection = (network.openConnection(URL(endpoint.url)) as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("Cache-Control", "no-cache")
            }
            val status = connection.responseCode
            if (status in 100..599) {
                TunnelProbeObservation(endpoint.name, success = true)
            } else {
                TunnelProbeObservation(endpoint.name, success = false, failure = "http_$status")
            }
        } catch (error: Exception) {
            TunnelProbeObservation(
                endpoint = endpoint.name,
                success = false,
                failure = probeFailureCode(error),
            )
        } finally {
            connection?.disconnect()
        }
    }

    private fun sessionTrigger(intent: Intent?): SessionTrigger = when {
        // START_STICKY restarts after the process was killed carry no intent.
        intent == null -> SessionTrigger.UNKNOWN
        intent.action == VpnService.SERVICE_INTERFACE -> SessionTrigger.ALWAYS_ON
        else -> SessionTrigger.fromWire(intent.getStringExtra(EXTRA_TRIGGER))
    }

    /** Starts a telemetry session, or labels the next attempt of the running one. */
    private fun beginOrContinueTelemetry(trigger: SessionTrigger, continuedCause: AttemptCause) {
        if (telemetry.active) {
            nextAttemptCause = continuedCause
            return
        }
        val settings = container.settings
        telemetry.begin(
            trigger,
            TelemetrySessionSettings(
                killSwitch = settings.killSwitchEnabled.value,
                autoRecovery = settings.autoHealingEnabled.value,
                splitTunnel = settings.splitTunnelMode.value != SplitTunnelMode.OFF ||
                    settings.routingPreset.value != RoutingPreset.GLOBAL,
                batteryUnrestricted = isBatteryUnrestricted(this),
            ),
        )
        nextAttemptCause = AttemptCause.INITIAL
    }

    private fun prepareTelemetryNetwork(network: Network) {
        if (!telemetry.active) return
        telemetry.prepareNetwork(network.toString(), networkType(network)) {
            container.telemetryTransport.networkToken(network)
        }
    }

    private fun networkType(network: Network): NetworkType =
        telemetryNetworkType(getSystemService(ConnectivityManager::class.java)?.getNetworkCapabilities(network))

    /** Relay-type engines negotiate with the server while starting; Xray starts locally. */
    private fun startStage(server: TunnelServer): AttemptStage =
        if (server.engine == TunnelEngineKind.XRAY) AttemptStage.CORE else AttemptStage.HANDSHAKE

    /** The tunnel was given up: Kill Switch holds traffic or the service stops. */
    private fun endTelemetryAfterFailure(enteredLockdown: Boolean, code: String) {
        if (enteredLockdown) telemetry.record { it.recovery(RecoveryAction.LOCKDOWN) }
        telemetry.finish(EndBy.ERROR, code)
    }

    private fun startStats() {
        statsJob?.cancel()
        totalRxBytesForPassiveHealth = 0L
        totalTxBytesForPassiveHealth = 0L
        lastRxProgressAtMs = 0L
        lastFreezeSuspectedAtMs = 0L
        statsJob = serviceScope.launch {
            val uid = Process.myUid()
            val startedAt = SystemClock.elapsedRealtime()
            val shared = sharingHost != null
            fun counters(): Pair<Long, Long>? = if (shared) {
                sharingTrafficControl?.counters()?.let { it.downlink to it.uplink }
            } else supportedTrafficValue(TrafficStats.getUidRxBytes(uid)) to supportedTrafficValue(TrafficStats.getUidTxBytes(uid))
            val initial = counters() ?: (0L to 0L)
            val initialRx = initial.first
            val initialTx = initial.second
            var lastRx = initialRx
            var lastTx = initialTx
            var lastSampleAt = startedAt
            var lastTsubasaSampleAt = startedAt
            var lastHotSwitchRefreshAt = startedAt
            val idleScreenOff = AtomicBoolean(false)

            coroutineScope {
                val statsWake = Channel<Unit>(Channel.CONFLATED)
                val powerWatcher = launch {
                    combine(
                        container.appPlatform.foregroundState,
                        container.powerState.interactive,
                    ) { foreground, interactive ->
                        foreground to interactive
                    }.distinctUntilChanged().drop(1).collect { (foreground, interactive) ->
                        if (foreground || interactive) {
                            idleScreenOff.set(false)
                            statsWake.trySend(Unit)
                        }
                    }
                }
                try {
                    while (isActive) {
                        val foreground = container.appPlatform.foregroundState.value
                        val interactive = container.powerState.interactive.value
                        val intervalMs = statsSampleIntervalMs(foreground, interactive, idle = idleScreenOff.get())
                        withTimeoutOrNull(intervalMs) { statsWake.receive() }
                        recoverLostNetwork(waking = false)
                        if (!coreRunning || currentNetwork == null || coreBoundNetwork != currentNetwork) continue
                        val now = SystemClock.elapsedRealtime()
                        // Forwarded bytes appear on both LAN and WAN in UID totals. Read each real
                        // inbound exactly once; unavailable stats never fall back to double counting.
                        val sample = counters() ?: continue
                        val rx = sample.first
                        val tx = sample.second
                        val elapsedMs = (now - lastSampleAt).coerceAtLeast(1)
                        val rxDelta = (rx - lastRx).coerceAtLeast(0)
                        val txDelta = (tx - lastTx).coerceAtLeast(0)
                        val rxRate = (rxDelta * 1000L) / elapsedMs
                        val txRate = (txDelta * 1000L) / elapsedMs
                        val currentForeground = container.appPlatform.foregroundState.value
                        val currentInteractive = container.powerState.interactive.value
                        idleScreenOff.set(!currentInteractive && rxDelta == 0L && txDelta == 0L)
                        val activeEngine = currentEngine
                        if (activeEngine?.kind == TunnelEngineKind.LEVIK_TSUBASA && telemetry.active) {
                            val tsubasaIntervalMs = tsubasaTelemetrySampleIntervalMs(
                                foreground = currentForeground,
                                interactive = currentInteractive,
                                hasTraffic = rxDelta > 0L || txDelta > 0L,
                                turboActive = activeEngine.hasActiveTurbo(),
                            )
                            if (tsubasaIntervalMs != null && now - lastTsubasaSampleAt >= tsubasaIntervalMs) {
                                lastTsubasaSampleAt = now
                                val prepared = currentPreparedSession
                                launch { recordTsubasaTelemetry(activeEngine, prepared) }
                            }
                        }
                        if (rxDelta > 0) {
                            totalRxBytesForPassiveHealth += rxDelta
                            lastRxProgressAtMs = now
                        }
                        if (txDelta > 0) {
                            totalTxBytesForPassiveHealth += txDelta
                        }
                        if (rxDelta > 0 || txDelta > 0) {
                            container.trafficHistoryStore.recordTraffic(rxDelta, txDelta)
                        }
                        if (freezeDetector.record(rx, tx, now)) onFreezeSuspected()
                        val shouldRefreshHotSwitchIds = currentForeground &&
                            now - lastHotSwitchRefreshAt >= HOT_SWITCH_IDS_REFRESH_MS
                        val nextHotSwitchIds = if (shouldRefreshHotSwitchIds) {
                            lastHotSwitchRefreshAt = now
                            availableHotSwitchIds()
                        } else null
                        VpnStateStore.update(coreOwner) { state ->
                            state.copy(
                                downloadedBytes = (rx - initialRx).coerceAtLeast(0),
                                uploadedBytes = (tx - initialTx).coerceAtLeast(0),
                                downloadBytesPerSecond = rxRate,
                                uploadBytesPerSecond = txRate,
                                connectedDurationSeconds = (now - startedAt) / 1000L,
                                hotSwitchServerIds = nextHotSwitchIds ?: state.hotSwitchServerIds,
                                mainSelectionCertain = hotSwitchOwner?.certain ?: state.mainSelectionCertain,
                            )
                        }
                        lastRx = rx
                        lastTx = tx
                        lastSampleAt = now
                    }
                } finally {
                    powerWatcher.cancel()
                    statsWake.close()
                }
            }
        }
    }

    private fun isNetworkMetered(network: Network?): Boolean {
        if (network == null) return false
        val capabilities = networkMonitor.reportedCapabilities(network)
            ?: getSystemService(ConnectivityManager::class.java)?.getNetworkCapabilities(network)
        return capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
    }

    private fun supportedTrafficValue(value: Long): Long =
        if (value == TrafficStats.UNSUPPORTED.toLong()) 0 else value.coerceAtLeast(0)

    private fun readPreparedProfile(): PreparedTunnelProfile {
        val bytes = container.secureStore.get(SecureFileStore.TUNNEL_PROFILE)
            ?: error("Encrypted tunnel profile is unavailable")
        return try {
            container.json.decodeFromString<PreparedTunnelProfile>(bytes.decodeToString())
        } finally {
            bytes.fill(0)
        }
    }

    private fun readSelectedServerId(): String? {
        val bytes = container.secureStore.get(SecureFileStore.SELECTED_SERVER) ?: return null
        return try {
            bytes.decodeToString()
        } finally {
            bytes.fill(0)
        }
    }

    private fun checkDisclosureConsent() {
        val bytes = container.secureStore.get(SecureFileStore.VPN_DISCLOSURE_CONSENT)
            ?: error("VPN disclosure consent is missing")
        try {
            check(bytes.contentEquals(CONSENT_VALUE))
        } finally {
            bytes.fill(0)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.vpn_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.vpn_notification_channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun showForeground(
        state: VpnConnectionState,
        serverName: String?,
        remainingSeconds: Long = 0,
        serverCountryCode: String? = currentServer?.countryCode,
        home: String? = null,
        pauseEndsAtMs: Long = 0L,
    ) {
        val confirmed = state != VpnConnectionState.CONNECTED || VpnStateStore.state.value.mainSelectionCertain
        val notification = buildNotification(
            state,
            serverName.takeIf { confirmed },
            remainingSeconds,
            serverCountryCode.takeIf { confirmed },
            home,
            pauseEndsAtMs,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(
        state: VpnConnectionState,
        serverName: String?,
        remainingSeconds: Long = 0,
        serverCountryCode: String? = currentServer?.countryCode,
        home: String? = null,
        pauseEndsAtMs: Long = 0L,
    ): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_APP,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            REQUEST_DISCONNECT,
            Intent(this, LevikVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val resumeIntent = PendingIntent.getService(
            this,
            REQUEST_RESUME,
            Intent(this, LevikVpnService::class.java).setAction(ACTION_RESUME),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pauseIntent = PendingIntent.getService(
            this,
            REQUEST_PAUSE,
            Intent(this, LevikVpnService::class.java)
                .setAction(ACTION_PAUSE)
                .putExtra(EXTRA_PAUSE_MINUTES, DEFAULT_PAUSE_MINUTES),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val formattedTime = String.format(
            java.util.Locale.US,
            "%02d:%02d",
            remainingSeconds / 60,
            remainingSeconds % 60,
        )

        val snapshot = VpnStateStore.state.value
        val status = when {
            state == VpnConnectionState.RECONNECTING && snapshot.internetCheck == InternetCheck.OFFLINE -> R.string.internet_offline
            state == VpnConnectionState.CONNECTED -> snapshot.connectionCheck()?.title
            else -> null
        }
        val text = if (status != null) getString(status) else when (state) {
            VpnConnectionState.CONNECTED -> getString(
                R.string.vpn_notification_connected,
                serverName.orEmpty(),
                countryDisplay(serverCountryCode),
            )
            VpnConnectionState.PAUSED -> when {
                home != null -> getString(R.string.vpn_notification_home, home)
                pauseEndsAtMs > 0L -> getString(R.string.vpn_notification_paused_chronometer)
                else -> getString(R.string.vpn_notification_paused, formattedTime)
            }
            VpnConnectionState.RECONNECTING -> getString(
                R.string.vpn_notification_reconnecting,
            )
            VpnConnectionState.CONNECTING -> getString(R.string.vpn_notification_connecting)
            VpnConnectionState.LOCKDOWN -> getString(R.string.vpn_notification_lockdown)
            else -> getString(R.string.vpn_notification_idle)
        }

        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(AppIconArtwork.smallIcon(this, container.settings.appIcon.value))
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

        if (state == VpnConnectionState.PAUSED) {
            if (home == null && pauseEndsAtMs > 0L) {
                builder
                    .setWhen(pauseEndsAtMs)
                    .setShowWhen(true)
                    .setUsesChronometer(true)
                    .setChronometerCountDown(true)
            }
            builder.addAction(
                R.drawable.ic_power,
                getString(R.string.vpn_notification_resume),
                resumeIntent,
            )
        }
        if (state == VpnConnectionState.CONNECTED) {
            builder.addAction(
                R.drawable.ic_refresh,
                getString(R.string.vpn_notification_pause),
                pauseIntent,
            )
        }
        builder.addAction(
            R.drawable.ic_power,
            getString(R.string.vpn_notification_disconnect),
            disconnectIntent,
        )

        return builder.build()
    }

    private data class PendingAutoFallback(
        val sourceServerId: String,
        val targetServerId: String,
    )

    private data class HealthCheckEndpoint(
        val name: String,
        val url: String,
    )

    private data class TunnelProbeObservation(
        val endpoint: String,
        val success: Boolean,
        val failure: String? = null,
    )

    private data class TunnelProbeResult(
        val observations: List<TunnelProbeObservation>,
    ) {
        val isAlive: Boolean = observations.any(TunnelProbeObservation::success)

        fun failureSummary(): String = observations
            .asSequence()
            .filterNot(TunnelProbeObservation::success)
            .joinToString(separator = ", ") { observation ->
                "${observation.endpoint}:${observation.failure ?: "failed"}"
            }
            .take(MAX_HEALTH_FAILURE_SUMMARY_LENGTH)
            .ifBlank { "no endpoint returned a valid response" }
    }

    companion object {
        private val SHARING_ACTIONS = setOf(SharingController.START_HOST, SharingController.STOP_HOST,
            SharingController.CONNECT_GUEST, SharingController.DISCONNECT_GUEST)
        const val ACTION_CONNECT = "com.leviknet.vpn.action.CONNECT"
        internal const val ACTION_RECHECK = "com.leviknet.vpn.action.RECHECK"
        internal const val ACTION_REPAIR = "com.leviknet.vpn.action.REPAIR"
        internal const val ACTION_CANCEL_REPAIR = "com.leviknet.vpn.action.CANCEL_REPAIR"
        internal const val ACTION_KEEP_REPAIR = "com.leviknet.vpn.action.KEEP_REPAIR"
        internal const val EXTRA_MEASURED_REVISION = "measured_route_revision"
        private val CHECK_ACTIONS = setOf(ACTION_RECHECK, ACTION_REPAIR, ACTION_CANCEL_REPAIR, ACTION_KEEP_REPAIR)
        const val ACTION_DISCONNECT = "com.leviknet.vpn.action.DISCONNECT"
        const val ACTION_RECONNECT = "com.leviknet.vpn.action.RECONNECT"
        const val ACTION_RECONFIGURE = "com.leviknet.vpn.action.RECONFIGURE"
        internal const val ACTION_RECONFIGURE_SERVICE_ROUTES = "com.leviknet.vpn.action.RECONFIGURE_SERVICE_ROUTES"
        const val ACTION_SWITCH_SERVER = "com.leviknet.vpn.action.SWITCH_SERVER"
        const val ACTION_AUTOMATIC_SELECTION = "com.leviknet.vpn.action.AUTOMATIC_SELECTION"
        const val EXTRA_HOT_SWITCH = "hot_switch"
        const val EXTRA_FORCE_RECONNECT = "force_reconnect"
        const val ACTION_PAUSE = "com.leviknet.vpn.action.PAUSE"
        const val ACTION_RESUME = "com.leviknet.vpn.action.RESUME"
        const val EXTRA_SERVER_ID = "com.leviknet.vpn.extra.SERVER_ID"
        internal const val EXTRA_SUBSCRIPTION_ID = "com.leviknet.vpn.extra.SUBSCRIPTION_ID"
        internal const val EXTRA_CORE_OWNER = "com.leviknet.vpn.extra.CORE_OWNER"
        const val EXTRA_PAUSE_MINUTES = "com.leviknet.vpn.extra.PAUSE_MINUTES"
        const val EXTRA_PAUSE_HOME = "com.leviknet.vpn.extra.PAUSE_HOME"

        /** Levik Home's pause ends when the phone leaves; this only bounds it. */
        const val HOME_PAUSE_MINUTES = 24 * 60
        private const val MAX_HOME_NAME = 60
        const val EXTRA_TRIGGER = "com.leviknet.vpn.extra.TRIGGER"
        const val EXTRA_END_BY = "com.leviknet.vpn.extra.END_BY"
        const val EXTRA_END_CODE = "com.leviknet.vpn.extra.END_CODE"
        private const val ACTION_PAUSE_RESUME_ALARM = "com.leviknet.vpn.action.PAUSE_RESUME_ALARM"

        private const val NOTIFICATION_CHANNEL_ID = "levik_vpn_connection"
        private const val LOG_TAG = "LevikVpnService"
        private const val NOTIFICATION_ID = 4101
        private const val REQUEST_OPEN_APP = 4102
        private const val REQUEST_DISCONNECT = 4103
        private const val REQUEST_RESUME = 4104
        private const val REQUEST_PAUSE = 4105
        private const val REQUEST_PAUSE_ALARM = 4106
        private const val DEFAULT_PAUSE_MINUTES = 15
        private const val STOP_STUCK_AFTER_MS = 10_000L
        private const val STUCK_STOP_RELEASE_MS = 10_000L
        private const val RECONNECT_DEBOUNCE_MS = 750L
        private const val NETWORK_HANDOVER_DEBOUNCE_MS = 2_000L
        private const val VALIDATION_LOSS_PROBE_COOLDOWN_MS = 60_000L
        private const val MOBILE_AUTOMATION_INITIAL_DELAY_MS = 8_000L
        private const val MOBILE_SCREEN_OFF_INTERVAL_MS = 15 * 60_000L
        private const val MOBILE_CONFIRM_INTERVAL_MS = 6_000L
        private const val ALLOWLIST_HOLD_MS = 30 * 60_000L
        private const val ALLOWLIST_MAX_CLIMBS = 4
        private const val AUTOMATIC_SWITCH_ROLLBACK_DELAY_MS = 1_000L
        private const val TRAFFIC_CHECK_DELAY_MS = 1_500L
        private const val LIVE_CHECK_GRACE_MS = 8_000L
        private const val HOT_SWITCH_IDS_REFRESH_MS = 5_000L
        private const val AUTO_HEALING_FAILURE_ROUNDS = 3
        private const val AUTO_HEALING_NETWORK_GRACE_MS = 20_000L
        private const val AUTO_HEALING_RECOVERY_COOLDOWN_MS = 5 * 60_000L
        private const val AUTO_HEALING_CANDIDATE_BACKOFF_MS = 15 * 60_000L
        private const val AUTO_HEALING_SCREEN_OFF_MAX_WAIT_MS = 25 * 60_000L
        private const val AUTO_HEALING_PASSIVE_WINDOW_MS = 45_000L
        private const val AUTO_HEALING_PASSIVE_MIN_RX_BYTES = 4 * 1024L
        private const val AUTO_HEALING_MAX_PASSIVE_SKIPS = 4
        private const val FINAL_TSUBASA_SAMPLE_TIMEOUT_MS = 750L
        private const val SHARING_HOST_CHECK_INTERVAL_MS = 15_000L
        private const val SHARING_HOST_SCREEN_OFF_CHECK_INTERVAL_MS = 60_000L
        private const val HEALTH_CHECK_TIMEOUT_MS = 4_000
        private const val RELAY_HEALTH_CHECK_TIMEOUT_MS = 12_000
        private const val MAX_HEALTH_FAILURE_SUMMARY_LENGTH = 220
        private const val RELAY_ENTITLEMENT_WATCHDOG_INTERVAL_MS = 600_000L
        private const val RELAY_RENEWAL_WAKE_LEAD_MS = 240_000L
        private const val RELAY_RENEWAL_RETRY_INTERVAL_MS = 60_000L
        private const val TRANSITION_WAKELOCK_TIMEOUT_MS = 45_000L
        private const val MAX_FAILURE_DETAIL_LENGTH = 300
        private val HEALTH_CHECK_ENDPOINTS = listOf(
            HealthCheckEndpoint("cloudflare", "https://1.1.1.1/cdn-cgi/trace"),
            HealthCheckEndpoint("google", "https://www.gstatic.com/generate_204"),
            HealthCheckEndpoint("apple", "https://captive.apple.com/hotspot-detect.html"),
        )
        private val CONSENT_VALUE = "accepted-v1".encodeToByteArray()
        private val NEXT_CORE_OWNER = AtomicLong(0)
    }
}

private data class NativeCleanup(
    val engine: TunnelEngineAdapter?,
    val prepared: PreparedTunnelEngineSession?,
    val lease: Long?,
    val tunInterface: ParcelFileDescriptor?,
    val probes: List<NativeRouteProbe>,
)

private class NetworkSetupException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

private val DOCUMENT_RELAY_ENGINES = setOf(TunnelEngineKind.LEVIK_RELAY, TunnelEngineKind.LEVIK_YANDEX)

/** Android can publish the VPN network a little later than the TUN. Only local lookups
 * are retried, with a bounded wait that ends immediately on a connection change. */
internal suspend fun <T : Any> awaitVpnNetwork(lookup: () -> T?): T? {
    lookup()?.let { return it }
    for (waitMs in listOf(100L, 200L, 400L, 800L, 1_500L)) {
        delay(waitMs)
        lookup()?.let { return it }
    }
    return null
}

internal fun statsSampleIntervalMs(
    foreground: Boolean,
    interactive: Boolean,
    idle: Boolean = false,
): Long = when {
    !interactive -> if (idle) 120_000L else 30_000L
    foreground -> 1_000L
    else -> 5_000L
}

internal fun tsubasaTelemetrySampleIntervalMs(
    foreground: Boolean,
    interactive: Boolean,
    hasTraffic: Boolean,
    turboActive: Boolean,
): Long? = when {
    !interactive && !hasTraffic && !turboActive -> null
    interactive && (hasTraffic || turboActive) -> 10_000L
    interactive -> 60_000L
    else -> 60_000L
}

internal fun shouldTriggerEngineDeviceWake(
    dozeExit: Boolean,
    screenOffDurationMs: Long,
    minScreenOffMs: Long = 15_000L,
): Boolean = dozeExit || screenOffDurationMs >= minScreenOffMs

internal fun sharingGuestProbeIntervalMs(
    connected: Boolean,
    steadyConnectedRounds: Int,
    interactive: Boolean,
): Long = when {
    !connected || steadyConnectedRounds < 2 -> 5_000L
    !interactive -> 60_000L
    else -> 30_000L
}

internal fun supportedUidTrafficTotalOrNull(rx: Long, tx: Long): Long? {
    val unsupported = TrafficStats.UNSUPPORTED.toLong()
    if (rx == unsupported || tx == unsupported || rx < 0L || tx < 0L) return null
    return rx + tx
}

internal fun resolveActiveTsubasaServerForReconnect(
    inMemoryProfile: PreparedTunnelProfile?,
    readPersistedProfile: () -> PreparedTunnelProfile?,
    subscriptionId: String?,
    serverId: String,
): TunnelServer? {
    val activeProfile = (inMemoryProfile ?: readPersistedProfile())
        ?.takeIf { it.subscriptionId == subscriptionId }
        ?: return null
    return activeProfile.servers.firstOrNull {
        it.id == serverId && it.engine == TunnelEngineKind.LEVIK_TSUBASA
    }
}

internal fun classifyTunnelEngineFailure(code: String): VpnFailure = when (code) {
    "relay_native_missing", "relay_process_start_failed", "game_native_missing",
    "tsubasa_native_missing", "tsubasa_load_failed", "tsubasa_self_test_failed",
    "tsubasa_module_denied", "tsubasa_denied_by_policy", "tsubasa_module_unavailable",
    "tsubasa_module_disabled", "tsubasa_incompatible_with_apk",
    "tsubasa_unsupported_abi", "tsubasa_core_unavailable",
    -> VpnFailure.CORE_UNAVAILABLE
    "relay_credential_expired", "tsubasa_credential_expired", "tsubasa_revoked",
    "tsubasa_service_routes_unsupported",
    -> VpnFailure.INVALID_PROFILE
    else -> VpnFailure.NETWORK
}
