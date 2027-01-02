package com.leviknet.vpn.core.platform

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.MainActivity
import com.leviknet.vpn.AccountNoticeActivity
import com.leviknet.vpn.R
import com.leviknet.vpn.core.auth.LoginApproval
import com.leviknet.vpn.core.auth.PendingApproval
import com.leviknet.vpn.core.drop.DropEngine
import com.leviknet.vpn.core.drop.DropNotifications
import com.leviknet.vpn.core.drop.DropTransferService
import com.leviknet.vpn.core.logger.AppLogger
import com.leviknet.vpn.core.network.ApiException
import com.leviknet.vpn.core.network.ServiceEndpoints
import com.leviknet.vpn.core.notification.AppIconArtwork
import com.leviknet.vpn.core.update.AppUpdateManager
import com.leviknet.vpn.data.AppIconManager
import com.leviknet.vpn.data.AppRepository
import com.leviknet.vpn.data.AppSettings
import com.leviknet.vpn.data.SessionStatus
import com.leviknet.vpn.vpn.ProtocolHistoryStore
import com.leviknet.vpn.vpn.ServerPinger
import com.leviknet.vpn.vpn.SmartAuto
import com.leviknet.vpn.vpn.SmartServerRanking
import com.leviknet.vpn.vpn.TunnelEngineKind
import com.leviknet.vpn.vpn.TunnelNetworkRequirement
import com.leviknet.vpn.vpn.TunnelServer
import com.leviknet.vpn.vpn.TsubasaHostBridge
import com.leviknet.vpn.vpn.TsubasaRevisionSyncThrottler
import com.leviknet.vpn.vpn.relayHosts
import com.leviknet.vpn.vpn.VpnConnectionState
import com.leviknet.vpn.vpn.VpnSnapshot
import com.leviknet.vpn.vpn.permitsMeasuredSwitch
import com.leviknet.vpn.vpn.VpnController
import com.leviknet.vpn.vpn.countryServers
import com.leviknet.vpn.vpn.isEligibleForAutomaticSelection
import com.leviknet.vpn.vpn.isMobileServer
import com.leviknet.vpn.vpn.isSmartAutoCandidate
import com.leviknet.vpn.vpn.telemetryProtocol
import java.io.File
import java.net.Proxy
import java.net.URL
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Keeps the app in step with the website and the user's other apps:
 * announcements and protocol advice from the anonymous configuration, and
 * the account's shared settings, docs/app-platform.md.
 */
class AppPlatform(
    private val context: Context,
    private val settings: AppSettings,
    private val repository: AppRepository,
    private val vpnController: VpnController,
    private val directNetwork: () -> Network?,
    private val scope: CoroutineScope,
    private val json: Json,
    updateManager: AppUpdateManager? = null,
    diagnosticsNote: (suspend () -> String)? = null,
    /** LevikDrop (Direct builds), docs/levik-drop.md. */
    val drop: DropEngine? = null,
    private val interactive: StateFlow<Boolean> = MutableStateFlow(true),
    private val tsubasaHost: TsubasaHostBridge? = null,
) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val configFile = File(context.noBackupFilesDir, CONFIG_FILE)
    private val configClient = RemoteConfigClient(BuildConfig.VERSION_NAME)
    private val configMutex = Mutex()
    private val syncMutex = Mutex()
    private val favoritesMutex = Mutex()

    @Volatile
    private var stored: StoredRemoteConfig? = null
    @Volatile
    private var dnsProviderSyncRejectedAtMs: Long? = null

    private data class OperatorProtocolRestrictions(val network: Network, val fetchedAtMs: Long, val protocols: Set<String>)

    @Volatile
    private var operatorProtocolRestrictions: OperatorProtocolRestrictions? = null

    @Volatile
    private var lastSyncAtMs = 0L

    /** The live node load, docs/app-platform.md "Node load"; in memory only. */
    @Volatile
    private var liveLoad: LiveLoad? = null

    @Volatile
    private var liveLoadUnsupportedUntilMs = 0L
    @Volatile private var liveLoadRetry: Pair<Long?, Long>? = null
    private var liveLoadJob: Deferred<Unit>? = null
    private val liveLoadLock = Any()

    /** Since when each server's node has been full, by server id. */
    private val fullSince = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastOverloadMoveAtMs: Long? = null

    private val foreground = MutableStateFlow(false)
    val foregroundState: StateFlow<Boolean> = foreground.asStateFlow()

    /** What the server holds for this phone; null when it holds nothing. */
    @Volatile
    private var sentPresence: PresenceReport? = null

    @Volatile
    private var lastReadySyncElapsedMs = 0L

    private val approvalsMutex = Mutex()
    private val noticesMutex = Mutex()
    private val shownNotices = LinkedHashSet<String>()
    private var approvalsExpiry: Job? = null

    private val mutableApprovals = MutableStateFlow<List<PendingApproval>>(emptyList())

    /** Sign-ins on the user's other devices waiting for this phone (Direct builds). */
    val approvals: StateFlow<List<PendingApproval>> = mutableApprovals.asStateFlow()

    private val maintenanceMutex = Mutex()
    private val maintenanceWake = Channel<Unit>(Channel.CONFLATED)
    private val configWake = Channel<Unit>(Channel.CONFLATED)
    private val rulesMutex = Mutex()
    private val tsubasaSyncThrottler = TsubasaRevisionSyncThrottler()
    private var tsubasaRevisionSyncJob: Job? = null
    @Volatile
    private var lastAttemptedTsubasaRev: Long = 0L
    @Volatile
    private var lastAttemptedTsubasaRevAtMs: Long = 0L
    private val idleMeter = IdleMeter()

    private val mutableMaintenance = MutableStateFlow<List<MaintenanceWindow>>(emptyList())

    /** Planned work on servers (Direct builds); the server list marks them and automatic choice skips them. */
    val maintenance: StateFlow<List<MaintenanceWindow>> = mutableMaintenance.asStateFlow()

    private val mutableServerSwitches = MutableSharedFlow<MaintenanceSwitch>(extraBufferCapacity = 1)

    /** The app moved the connection by itself: before a server's maintenance, or for the remote. */
    val serverSwitches: SharedFlow<MaintenanceSwitch> = mutableServerSwitches.asSharedFlow()

    /** Set while the app is on the screen: refreshes the profile the way the refresh button does. */
    @Volatile
    var profileRefresher: (suspend () -> Unit)? = null

    /** The remote (Direct builds), docs/app-platform.md "Remote". */
    val remote: RemoteControl? = if (REMOTE_ENABLED && diagnosticsNote != null) {
        RemoteControl(
            context = context,
            settings = settings,
            repository = repository,
            vpnController = vpnController,
            updateManager = updateManager,
            actions = object : RemoteActions {
                override suspend fun moveToFastestServer() = this@AppPlatform.moveToFastestServer()
                override suspend fun refreshProfile() {
                    profileRefresher?.invoke() ?: repository.refreshAccount()
                }
                override suspend fun diagnosticsNote(): String = diagnosticsNote()
            },
            scope = scope,
            notify = ::postMessage,
        )
    } else {
        null
    }

    private val mutableAnnouncements = MutableStateFlow<List<AppAnnouncement>>(emptyList())
    val announcements: StateFlow<List<AppAnnouncement>> = mutableAnnouncements.asStateFlow()

    private val mutableSyncEnabled = MutableStateFlow(preferences.getBoolean(SYNC_ENABLED, true))
    val syncEnabled: StateFlow<Boolean> = mutableSyncEnabled.asStateFlow()

    private val mutableSyncedAt = MutableStateFlow(preferences.getLong(SYNCED_AT, 0L).takeIf { it > 0L })
    val syncedAt: StateFlow<Long?> = mutableSyncedAt.asStateFlow()

    /** The local rollout salt; it never leaves the phone. */
    private val salt: String by lazy {
        preferences.getString(SALT, null)?.takeIf { SALT_PATTERN.matches(it) } ?: ByteArray(16)
            .also(SecureRandom()::nextBytes)
            .joinToString("") { "%02x".format(it) }
            .also { preferences.edit(commit = true) { putString(SALT, it) } }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        scope.launch {
            stored = loadStored()
            applyCoreUpdatePolicyFromConfig(stored?.config)
            publishAnnouncements()
            publishMaintenance()
            refreshConfigIfStale()
            while (true) {
                val baseMs = (stored?.config?.refreshAfterSeconds ?: DEFAULT_REFRESH_S) * 1_000L
                val screenOffBackground = !interactive.value && !foreground.value
                val waitMs = configRefreshWaitMs(baseMs, interactive.value, foreground.value)
                awaitDelayOrWake(
                    timeoutMs = waitMs,
                    wake = configWake,
                    interactive = interactive,
                    waitForInteractive = screenOffBackground,
                    minInteractiveDelayMs = if (screenOffBackground) baseMs else 0L,
                )
                val ageMs = System.currentTimeMillis() - (stored?.fetchedAtMs ?: 0L)
                if (stored == null || ageMs >= (baseMs - 2_000L).coerceAtLeast(0L)) {
                    refreshConfig()
                }
                if (vpnController.state.value.state == VpnConnectionState.CONNECTED) applyServiceRoutes()
            }
        }
        scope.launch {
            repository.session.collect { status ->
                when (status) {
                    SessionStatus.Authenticated -> {
                        drop?.start()
                        syncSettings()
                    }
                    SessionStatus.SignedOut -> {
                        forgetSyncState()
                        forgetApprovals()
                        tsubasaRevisionSyncJob?.cancel()
                        tsubasaRevisionSyncJob = null
                        tsubasaSyncThrottler.reset()
                        lastAttemptedTsubasaRev = 0L
                        lastAttemptedTsubasaRevAtMs = 0L
                        remote?.forget()
                        drop?.signedOut()
                    }
                    SessionStatus.Loading -> Unit
                }
            }
        }
        scope.launch {
            repository.revokedTsubasaAccess.collect { subscriptionId ->
                val snapshot = vpnController.state.value
                if (snapshot.engine == TunnelEngineKind.LEVIK_TSUBASA &&
                    snapshot.state in setOf(VpnConnectionState.CONNECTED, VpnConnectionState.CONNECTING, VpnConnectionState.RECONNECTING) &&
                    (snapshot.subscriptionId == subscriptionId || snapshot.subscriptionId == null)
                ) {
                    vpnController.disconnect(com.leviknet.vpn.core.telemetry.SessionEnd(com.leviknet.vpn.core.telemetry.EndBy.SYSTEM, "tsubasa_revoked"))
                }
            }
        }
        scope.launch {
            repository.account.collect { account ->
                val serverRev = account?.tsubasaRevision ?: return@collect
                if (serverRev > 0L && tsubasaHost?.isEnabled() == true) {
                    val cachedRev = repository.cachedTsubasaRevision()
                    if (serverRev > cachedRev) scheduleTsubasaRevisionSync(serverRev)
                }
            }
        }
        scope.launch {
            repository.revokedTunnelAccess.collect { subscriptionId ->
                val snapshot = vpnController.state.value
                if (snapshot.state in setOf(VpnConnectionState.CONNECTED, VpnConnectionState.CONNECTING, VpnConnectionState.RECONNECTING) &&
                    (snapshot.subscriptionId == subscriptionId || snapshot.subscriptionId == null && snapshot.state == VpnConnectionState.CONNECTING)
                ) {
                    vpnController.disconnect(com.leviknet.vpn.core.telemetry.SessionEnd(com.leviknet.vpn.core.telemetry.EndBy.SYSTEM, null))
                }
            }
        }
        scope.launch {
            vpnController.state.map { snapshot ->
                snapshot.serverId.takeIf { snapshot.state == VpnConnectionState.CONNECTED }
            }.distinctUntilChanged().collectLatest { connectedServer ->
                if (connectedServer != null) applyServiceRoutes()
            }
        }
        if (SHARE_FAVORITES) {
            scope.launch {
                // Starring a server here, a new server list or the account's list: bring both sides together.
                combine(settings.favoriteServerIds, repository.tunnelProfile, settings.favoriteNodes) { _, profile, _ ->
                    profile?.servers
                }.collectLatest { servers -> if (servers != null) reconcileFavorites(servers) }
            }
        }
        if (LIVE_ENABLED) {
            scope.launch {
                // Online while on the screen or while the VPN runs; suspend cleanly after a short
                // screen-off grace only when presence sharing is off and no Drop transfer is active.
                val hasActiveDropTransfer: Flow<Boolean> = drop?.snapshot?.map { snap ->
                    snap.transfers.any { it.state.open || it.held }
                }?.distinctUntilChanged() ?: flowOf(false)
                val sessionOnlineFlow = combine(
                    repository.session,
                    foreground,
                    vpnController.state.map { it.state }.distinctUntilChanged(),
                ) { session, visible, state ->
                    Triple(session == SessionStatus.Authenticated, visible, state)
                }
                val powerPresenceFlow = combine(
                    interactive,
                    settings.sharePresence,
                    hasActiveDropTransfer,
                ) { screenOn, share, activeDrop ->
                    Triple(screenOn, share, activeDrop)
                }
                combine(sessionOnlineFlow, powerPresenceFlow) { (authenticated, visible, state), (screenOn, share, activeDrop) ->
                    val baseOnline = authenticated && PresencePolicy.online(visible, state)
                    val keepLive = PresencePolicy.shouldKeepLiveStream(
                        authenticated = authenticated,
                        foreground = visible,
                        vpnState = state,
                        interactive = screenOn,
                        sharePresence = share,
                        hasOpenOrHeldDropTransfer = activeDrop,
                    )
                    baseOnline to keepLive
                }.distinctUntilChanged().transformLatest { (baseOnline, keepLive) ->
                    when {
                        !baseOnline -> emit(LiveStreamMode.OFFLINE)
                        keepLive -> emit(LiveStreamMode.ONLINE)
                        else -> {
                            delay(PresencePolicy.SCREEN_OFF_GRACE_MS)
                            emit(LiveStreamMode.SCREEN_OFF_SUSPENDED)
                        }
                    }
                }.distinctUntilChanged().collectLatest { mode ->
                    when (mode) {
                        LiveStreamMode.ONLINE -> {
                            // LevikDrop can receive exactly while the event stream is open.
                            drop?.setOnline(true)
                            coroutineScope {
                                launch { runEventStream() }
                                launch { runPresence() }
                            }
                        }
                        LiveStreamMode.SCREEN_OFF_SUSPENDED -> {
                            drop?.setOnline(false)
                            withdrawPresence()
                        }
                        LiveStreamMode.OFFLINE -> {
                            drop?.setOnline(false)
                            lastReadySyncElapsedMs = 0L
                            withdrawPresence()
                        }
                    }
                }
            }
        }
        drop?.let { engine ->
            scope.launch {
                // Offers and finished transfers reach the user outside the app; on the screen the app shows them.
                engine.notices.collect { notice -> if (!foreground.value) DropNotifications.notice(context, notice) }
            }
            scope.launch {
                // A transfer the user started or accepted goes on with the app in the background.
                engine.snapshot.map { snapshot -> snapshot.transfers.any { it.held } }
                    .distinctUntilChanged()
                    .collect { held -> if (held) DropTransferService.start(context) }
            }
        }
        if (HOME_ENABLED) {
            scope.launch {
                HomeWatcher(context, settings, repository, vpnController, directNetwork, foregroundState, interactive).run()
            }
        }
        scope.launch {
            combine(
                vpnController.state.map { (it.state == VpnConnectionState.CONNECTED) to it.serverId }.distinctUntilChanged(),
                settings.automaticServer,
                interactive,
                foreground,
                repository.tunnelProfile,
            ) { (connected, serverId), automatic, screenOn, visible, profile ->
                val active = connected && automatic && screenOn &&
                    profile?.servers?.any { it.id == serverId && it.isSmartAutoCandidate() } == true
                if (active) LiveLoadPolicy.connectedIntervalMs(visible) else null
            }.distinctUntilChanged().collectLatest { intervalMs ->
                if (intervalMs == null) return@collectLatest
                while (true) {
                    refreshNodeLoad(maxAgeMs = intervalMs, waitMs = 0L)
                    delay(intervalMs)
                }
            }
        }
        if (MAINTENANCE_ENABLED) {
            scope.launch {
                vpnController.state.collect { snapshot ->
                    if (snapshot.state == VpnConnectionState.CONNECTED) {
                        idleMeter.record(snapshot.downloadedBytes + snapshot.uploadedBytes, System.currentTimeMillis())
                    } else {
                        idleMeter.reset()
                    }
                }
            }
            scope.launch {
                combine(
                    vpnController.state.map { it.state to it.serverId }.distinctUntilChanged(),
                    settings.automaticServer,
                    interactive,
                    foreground,
                ) { _, _, _, _ -> Unit }.collect { maintenanceWake.trySend(Unit) }
            }
            scope.launch {
                while (true) {
                    publishMaintenance()
                    checkMaintenance()
                    val delayMs = computeNextMaintenanceDelayMs()
                    if (delayMs == null) {
                        maintenanceWake.receive()
                    } else {
                        withTimeoutOrNull(delayMs) { maintenanceWake.receive() }
                    }
                }
            }
        }
        scope.launch {
            // Local edits are sent shortly after the user stops changing them.
            combine(
                listOf<Flow<Any?>>(
                    settings.routingPreset, settings.automaticServer, settings.autoHealingEnabled,
                    settings.killSwitchEnabled, settings.useDoh, settings.antiDpiEnabled,
                    settings.antiDpiPackets, settings.antiDpiLength, settings.antiDpiInterval,
                    settings.favoriteNodes, settings.sharePresence, settings.dnsProvider,
                ),
            ) { localValues() }
                .distinctUntilChanged()
                .collectLatest { values ->
                    delay(SETTINGS_PUSH_DELAY_MS)
                    if (loadSettings(BASELINE)?.let { it != values } == true) scope.launch { syncSettings() }
                }
        }
    }

    /** The app came to the screen: catch up with what changed meanwhile. */
    fun onForeground() {
        foreground.value = true
        scope.launch {
            refreshConfigIfStale()
            if (System.currentTimeMillis() - lastSyncAtMs >= SETTINGS_SYNC_INTERVAL_MS) syncSettings()
        }
    }

    fun onBackground() {
        foreground.value = false
    }

    /** Best effort before signing out; the server forgets the phone on its own three minutes later. */
    suspend fun withdrawPresence() {
        if (sentPresence == null) return
        sentPresence = null
        try {
            repository.clearPresence()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLogger.w(TAG, "Could not clear presence: ${error.javaClass.simpleName}")
        }
    }

    fun dismissAnnouncement(id: String) {
        val dismissed = rememberedIds(preferences.getStringSet(DISMISSED, emptySet()).orEmpty(), listOf(id))
        preferences.edit(commit = true) { putStringSet(DISMISSED, dismissed) }
        publishAnnouncements()
    }

    fun flagEnabled(key: String): Boolean = RemoteConfigPolicy.flagEnabled(stored?.config, key, salt)

    /** Smart Auto selection for Tsubasa is gated behind its own rollout flag and excluded when mandatory service routes apply. */
    fun tsubasaSmartAutoEnabled(): Boolean =
        flagEnabled(RemoteConfigPolicy.FLAG_TSUBASA_SMART_AUTO) && !repository.requiresLocalServiceRoutes()

    private fun applyCoreUpdatePolicyFromConfig(config: RemoteConfig?) {
        val host = tsubasaHost ?: return
        host.setOptionalCoreModules(
            tuic = flagEnabled(RemoteConfigPolicy.FLAG_TUIC_CORE_MODULE),
            trustTunnel = flagEnabled(RemoteConfigPolicy.FLAG_TRUSTTUNNEL_CORE_MODULE),
        )
        host.setRemoteCoreUpdatesEnabled(flagEnabled(RemoteConfigPolicy.FLAG_TSUBASA_CORE_UPDATES))
        config?.coreCatalogRevisions?.forEach { (moduleId, revision) ->
            host.notifyCatalogRevisionHint(moduleId, revision)
        }
    }

    /** Schedules a jittered, rate-limited Tsubasa assignment refresh without exceeding 30 req/10 min. */
    internal fun scheduleTsubasaRevisionSync(announcedRevision: Long? = null) {
        if (repository.session.value != SessionStatus.Authenticated || tsubasaHost?.isEnabled() != true) return
        if (tsubasaRevisionSyncJob?.isActive == true) return
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val tsubasaActive = vpnController.state.value.engine == TunnelEngineKind.LEVIK_TSUBASA &&
            vpnController.state.value.state in setOf(
                VpnConnectionState.CONNECTED,
                VpnConnectionState.CONNECTING,
                VpnConnectionState.RECONNECTING,
            )
        if (shouldSkipTsubasaRevisionSync(
                announcedRevision = announcedRevision,
                lastAttemptedRevision = lastAttemptedTsubasaRev,
                elapsedSinceAttemptMs = (nowElapsed - lastAttemptedTsubasaRevAtMs).coerceAtLeast(0L),
                interactive = interactive.value,
                foreground = foreground.value,
                tsubasaActive = tsubasaActive,
            )
        ) return
        val delayMs = tsubasaSyncThrottler.nextDelayMs() ?: return
        tsubasaRevisionSyncJob = scope.launch {
            try {
                delay(delayMs)
                if (repository.session.value != SessionStatus.Authenticated) return@launch
                if (!tsubasaSyncThrottler.tryAcquire()) return@launch
                val subscriptionId = settings.selectedSubscriptionId.value
                    ?: repository.tunnelProfile.value?.subscriptionId
                    ?: return@launch
                if (announcedRevision != null && announcedRevision > 0L) {
                    lastAttemptedTsubasaRev = announcedRevision
                    lastAttemptedTsubasaRevAtMs = android.os.SystemClock.elapsedRealtime()
                }
                try {
                    val refresher = profileRefresher
                    if (refresher != null) {
                        refresher()
                    } else {
                        repository.prepareTunnel(subscriptionId)
                    }
                    tsubasaSyncThrottler.recordSuccess()
                    if (announcedRevision != null && repository.cachedTsubasaRevision(subscriptionId) >= announcedRevision) {
                        lastAttemptedTsubasaRev = 0L
                        lastAttemptedTsubasaRevAtMs = 0L
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    tsubasaSyncThrottler.recordFailure()
                }
            } finally {
                tsubasaRevisionSyncJob = null
            }
        }
    }

    fun protocolAdvice(): ProtocolAdvice? = RemoteConfigPolicy.currentAdvice(stored, System.currentTimeMillis())

    fun isProtocolDisabled(server: TunnelServer): Boolean =
        isProtocolDisabled(server, operatorProtocolRestrictions?.let { directNetwork() })

    fun isProtocolDisabled(server: TunnelServer, network: Network?): Boolean {
        val now = System.currentTimeMillis()
        val operator = operatorProtocolRestrictions?.takeIf {
            it.network == network && now - it.fetchedAtMs in 0 until RemoteConfigPolicy.OPERATOR_PROTOCOL_RESTRICTIONS_TTL_MS &&
                (server.networkRequirement != TunnelNetworkRequirement.CELLULAR_ALLOWLIST ||
                    context.getSystemService(ConnectivityManager::class.java)?.getNetworkCapabilities(network)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true)
        }?.protocols.orEmpty()
        return RemoteConfigPolicy.isProtocolDisabled(server.telemetryProtocol().wire, stored, operator, now)
    }

    /** Server load by node id for the list: full nodes as 1, nothing once the reading is too old. */
    fun nodeLoad(): Map<String, Double> = LiveLoadPolicy.shown(nodeLoadView())

    /** What Smart Auto ranks with, docs/app-platform.md "Node load". */
    fun nodeLoadView(nowMs: Long = System.currentTimeMillis()): NodeLoadView = LiveLoadPolicy.view(liveLoad, stored, nowMs)

    /** Smart Auto: free servers whose protocol works on this network, docs/app-platform.md "Smart Auto". */
    val smartAuto = SmartAuto(
        context = context,
        history = ProtocolHistoryStore(context, json),
        loadView = { nodeLoadView() },
        spreadSalt = { salt },
        advice = ::protocolAdvice,
        transportSniPolicy = ::transportSniPolicy,
        manualFragmentationEnabled = { settings.antiDpiEnabled.value },
        physicalNetwork = directNetwork,
        probeSettings = { manualFragmentation -> listOf(
            manualFragmentation.toString(), settings.antiDpiPackets.value,
            settings.antiDpiLength.value, settings.antiDpiInterval.value,
            settings.dnsProvider.value.name, settings.customDnsIpv4.value,
            settings.useDoh.value.toString(), settings.customDohUrl.value,
            xhttpMuxHosts().sorted().joinToString(","),
        ) },
    )

    /**
     * Asks for the live node load when the last answer is older than
     * [maxAgeMs], waiting [waitMs] at most: a slow answer serves the next
     * choice. An older website without the endpoint gets the configuration
     * asked for again instead, as before.
     */
    suspend fun refreshNodeLoad(maxAgeMs: Long = LiveLoadPolicy.MAX_AGE_MS, waitMs: Long = NODE_LOAD_WAIT_MS) {
        val networkHandle = directNetwork()?.networkHandle
        liveLoadRetry?.let { (network, until) ->
            if (network == networkHandle && android.os.SystemClock.elapsedRealtime() < until) return
        }
        val now = System.currentTimeMillis()
        val refresh = if (now < liveLoadUnsupportedUntilMs) {
            if (now - (stored?.fetchedAtMs ?: 0L) < NODE_LOAD_MAX_AGE_MS) return
            scope.async { refreshConfig() }
        } else {
            if (now - (liveLoad?.fetchedAtMs ?: 0L) < maxAgeMs) return
            synchronized(liveLoadLock) {
                liveLoadJob?.takeIf(Deferred<Unit>::isActive) ?: scope.async { fetchLiveLoad() }.also { liveLoadJob = it }
            }
        }
        if (waitMs > 0) withTimeoutOrNull(waitMs) { refresh.await() }
    }

    private suspend fun fetchLiveLoad() {
        val etag = liveLoad?.etag
        // The phone's own network first: the website then sees the operator and answers with its quality.
        val network = directNetwork()
        val physical = network?.let { configClient.load(it, etag) }
        val answer = physical ?: configClient.load(null, etag)
        // Operator quality and backoff belong to the network that made the request.
        if (network != directNetwork()) return
        if (answer == null || answer is LiveLoadAnswer.RetryLater) {
            val delayMs = answer?.delayMs ?: 15_000L
            liveLoadRetry = network?.networkHandle to (android.os.SystemClock.elapsedRealtime() + delayMs + Random.nextLong(1_001L))
            return
        }
        liveLoadRetry = null
        val throughTunnel = physical == null && vpnController.state.value.state !in INACTIVE_TUNNEL
        val now = System.currentTimeMillis()
        if (answer == LiveLoadAnswer.Unsupported) {
            liveLoadUnsupportedUntilMs = now + LiveLoadPolicy.UNSUPPORTED_RETRY_MS
            if (now - (stored?.fetchedAtMs ?: 0L) >= NODE_LOAD_MAX_AGE_MS) refreshConfig()
            return
        }
        liveLoad = LiveLoadPolicy.merge(liveLoad, answer, now, throughTunnel)
        trackFullServers(now)
    }

    /** Remembers since when each server's node has been full; a node with room again is forgotten. */
    private fun trackFullServers(nowMs: Long) {
        val full = nodeLoadView(nowMs).full.associateWith { 1.0 }
        for (server in repository.tunnelProfile.value?.servers.orEmpty()) {
            if (FavoriteNodes.load(full, server) == null) fullSince.remove(server.id) else fullSince.putIfAbsent(server.id, nowMs)
        }
    }

    fun xhttpMuxHosts(): Set<String> = stored?.config?.xhttpMuxHosts.orEmpty()

    fun transportSniPolicy(): TransportSniPolicy =
        RemoteConfigPolicy.currentTransportSni(stored, System.currentTimeMillis())

    /** True while the server is under maintenance or about to be: it is not chosen automatically. */
    fun underMaintenance(server: TunnelServer, nowMs: Long = System.currentTimeMillis()): Boolean =
        ServerMaintenance.windowFor(mutableMaintenance.value, FavoriteNodes.nodeId(server), nowMs) != null

    /** Leaves out servers under maintenance, unless that would leave none. */
    fun avoidMaintenance(servers: List<TunnelServer>, nowMs: Long = System.currentTimeMillis()): List<TunnelServer> =
        ServerMaintenance.avoid(servers, mutableMaintenance.value, FavoriteNodes::nodeId, nowMs)

    /** The cabinet page signed in through a one-time link, or the plain page when that fails. */
    suspend fun cabinetUrl(target: CabinetTarget): String = try {
        repository.webHandoffUrl(target.path) ?: AppLinks.cabinetFallbackUrl(target)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        AppLogger.w(TAG, "Signed-in cabinet link unavailable: ${error.javaClass.simpleName}")
        AppLinks.cabinetFallbackUrl(target)
    }

    fun setSyncEnabled(enabled: Boolean) {
        if (mutableSyncEnabled.value == enabled) return
        // Turning sync on joins the account's settings; turning it off forgets unsent edits.
        preferences.edit(commit = true) {
            putBoolean(SYNC_ENABLED, enabled)
            remove(PENDING)
            remove(BASELINE)
            remove(SYNCED_AT)
        }
        mutableSyncEnabled.value = enabled
        mutableSyncedAt.value = null
        if (enabled) scope.launch { syncSettings() }
    }

    private suspend fun refreshConfigIfStale() {
        val current = stored
        val age = System.currentTimeMillis() - (current?.fetchedAtMs ?: 0L)
        if (current == null || age >= current.config.refreshAfterSeconds * 1_000L) refreshConfig()
    }

    private suspend fun refreshConfig() = configMutex.withLock {
        val syncedDnsBefore = canSyncDnsProvider()
        val network = directNetwork()
        val physical = network?.let { configClient.fetch(it) }
        val fetched = physical ?: configClient.fetch(null) ?: return@withLock
        // Without the physical network the request may have gone through the tunnel.
        val direct = physical != null || vpnController.state.value.state in INACTIVE_TUNNEL
        val now = System.currentTimeMillis()
        val next = RemoteConfigPolicy.merge(stored, fetched.first, fetched.second, now, direct)
        if (network != null && physical != null && network == directNetwork()) {
            operatorProtocolRestrictions = OperatorProtocolRestrictions(network, now, fetched.second.disabledProtocols.operator)
        }
        stored = next
        applyCoreUpdatePolicyFromConfig(next.config)
        if (!syncedDnsBefore && canSyncDnsProvider()) scope.launch { syncSettings() }
        runCatching {
            withContext(Dispatchers.IO) {
                val temporary = File(configFile.path + ".tmp")
                temporary.writeText(RemoteConfigPolicy.encodeStored(next).toString())
                if (!temporary.renameTo(configFile)) temporary.delete()
            }
        }.onFailure { AppLogger.w(TAG, "Could not save app configuration") }
        publishAnnouncements()
        if (MAINTENANCE_ENABLED) {
            publishMaintenance()
            maintenanceWake.trySend(Unit)
        }
    }

    /** Windows that have not ended; the server sends only those within the next day. */
    private fun publishMaintenance() {
        if (!MAINTENANCE_ENABLED) return
        val now = System.currentTimeMillis()
        val current = stored?.config?.maintenance.orEmpty().filter { it.endsAtMs > now }
        if (mutableMaintenance.value != current) {
            mutableMaintenance.value = current
            maintenanceWake.trySend(Unit)
        }
    }

    private fun computeNextMaintenanceDelayMs(): Long? {
        val now = System.currentTimeMillis()
        val snapshot = vpnController.state.value
        val connected = snapshot.state == VpnConnectionState.CONNECTED
        val current = if (connected) {
            repository.tunnelProfile.value?.servers?.firstOrNull { it.id == snapshot.serverId }
        } else null
        return nextMaintenanceCheckDelayMs(
            nowMs = now,
            windows = mutableMaintenance.value,
            connectedNodeId = current?.let(FavoriteNodes::nodeId),
            legacyOverloadActive = connected && !smartAuto.liveMainManaged &&
                settings.automaticServer.value && current?.isSmartAutoCandidate() == true,
            currentNodeFull = current != null && fullSince.containsKey(current.id),
            interactive = interactive.value,
            foreground = foreground.value,
        )
    }

    /**
     * Moves the connection off a server before its maintenance: while it is
     * idle, or two minutes before the start at the latest. The app does not
     * move back afterwards, docs/app-platform.md.
     */
    private suspend fun checkMaintenance() {
        if (!MAINTENANCE_ENABLED || !maintenanceMutex.tryLock()) return
        try {
            val now = System.currentTimeMillis()
            val snapshot = vpnController.state.value
            if (!snapshot.permitsMeasuredSwitch(snapshot.ownerGeneration, snapshot.routeRevision)) return
            val servers = repository.tunnelProfile.value?.servers ?: return
            val current = servers.firstOrNull { it.id == snapshot.serverId } ?: return
            val move = ServerMaintenance.move(
                ServerMaintenance.windowFor(mutableMaintenance.value, FavoriteNodes.nodeId(current), now),
                now,
            )
            if (move == MaintenanceMove.STAY) {
                checkOverload(current, servers, now, snapshot)
                return
            }
            if (move == MaintenanceMove.WHEN_IDLE && !idleMeter.idle(now)) return
            // The same country first, docs/app-platform.md "Server list".
            val neighbours = countryServers(servers, current.countryCode)
            val target = neighbours.takeIf { it.size > 1 }?.let { fastestOfKind(current, it, now, includeCurrent = false) }
                ?: fastestOfKind(current, servers, now, includeCurrent = false) ?: run {
                AppLogger.w(TAG, "No server to move to before maintenance")
                return
            }
            AppLogger.i(TAG, "Moving off a server before its maintenance")
            if (!vpnController.switchAfterMeasurement(snapshot, target.id)) return
            idleMeter.reset()
            mutableServerSwitches.tryEmit(MaintenanceSwitch(current.id, target.id))
            postMessage(
                MAINTENANCE_NOTIFICATION_ID,
                context.getString(R.string.maintenance_moved_title, current.name),
                context.getString(R.string.maintenance_moved_body, target.name),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLogger.w(TAG, "Could not move before maintenance: ${error.javaClass.simpleName}")
        } finally {
            maintenanceMutex.unlock()
        }
    }

    /**
     * Stage 4, docs/app-platform.md "Smart Auto": an automatic connection on a
     * node that stayed full moves, but only while it is idle, so nothing the
     * user does is cut, and at most every half hour. The load is asked for
     * every ten minutes while the screen is on, every two while the node is
     * full, and never otherwise.
     */
    private suspend fun checkOverload(current: TunnelServer, servers: List<TunnelServer>, now: Long, initial: VpnSnapshot) {
        if (smartAuto.liveMainManaged) return
        if (!settings.automaticServer.value || !current.isSmartAutoCandidate()) return
        val every = when {
            fullSince.containsKey(current.id) -> LiveLoadPolicy.FULL_RECHECK_MS
            screenOn() -> LiveLoadPolicy.connectedIntervalMs(foreground.value)
            else -> return
        }
        refreshNodeLoad(maxAgeMs = every, waitMs = 0L)
        val since = fullSince[current.id] ?: return
        val due = { currentScore: Double?, bestScore: Double? ->
            SmartServerRanking.overloadMoveDue(
                fullSinceMs = since,
                loadAgeMs = nodeLoadView(now).ageMs,
                idle = idleMeter.idle(now),
                lastMoveAtMs = lastOverloadMoveAtMs,
                currentScore = currentScore,
                bestScore = bestScore,
                nowMs = now,
            )
        }
        // Everything but the comparison first: pings cost something.
        if (!due(1.0, 0.0)) return
        val pool = servers.filter {
            it.isSmartAutoCandidate(tsubasaSmartAutoEnabled()) && !isProtocolDisabled(it) && !underMaintenance(it, now)
        }
        val measured = supervisorScope {
            pool.map { server -> async(Dispatchers.IO) { server.id to runCatching { ServerPinger.measure(server) }.getOrNull() } }
                .awaitAll()
        }.toMap()
        val relays = relayHosts(servers)
        val target = smartAuto.rank(pool, measured, relays = relays).firstNotNullOfOrNull { ranked ->
            pool.firstOrNull { it.id == ranked.id && it.id != current.id }
                ?.takeIf { measured[it.id] != null || !ServerPinger.silenceMeansDown(it) }
                ?.let { it to ranked.score }
        } ?: return
        if (fullSince.containsKey(target.first.id) || !due(smartAuto.score(current, measured, relays), target.second)) return
        val snapshot = vpnController.state.value
        if (snapshot.state != VpnConnectionState.CONNECTED || snapshot.serverId != current.id) return
        AppLogger.i(TAG, "Smart Auto: moving off a full node")
        if (!settings.automaticServer.value || !vpnController.switchAfterMeasurement(initial, target.first.id)) return
        lastOverloadMoveAtMs = now
        idleMeter.reset()
        mutableServerSwitches.tryEmit(MaintenanceSwitch(current.id, target.first.id))
    }

    private fun screenOn(): Boolean = interactive.value

    /**
     * "It's not the VPN", docs/app-platform.md "Diagnosis": the phone's own
     * network and the website's view of it, asked through that network so the
     * server sees the operator rather than a Levik server.
     */
    suspend fun diagnosisNetwork(): Triple<LocalNetwork, Boolean, DiagnoseReport?> {
        val physical = directNetwork()
        val capabilities = physical?.let {
            context.getSystemService(android.net.ConnectivityManager::class.java)?.getNetworkCapabilities(it)
        }
        val local = when {
            physical == null -> LocalNetwork.NONE
            capabilities?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true ->
                LocalNetwork.CAPTIVE
            else -> LocalNetwork.OK
        }
        val cellular = capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val report = if (local == LocalNetwork.OK) configClient.diagnose(physical) else null
        return Triple(local, cellular, report)
    }

    /** "Best server" from a diagnosis: automatic choice, and a running connection moves at once. */
    suspend fun useBestServer() {
        if (!settings.automaticServer.value) settings.setAutomaticServer(true)
        moveToFastestServer()
    }

    /** The remote asked for the automatic server: move a running connection to the fastest one. */
    private suspend fun moveToFastestServer() {
        val snapshot = vpnController.state.value
        if (!snapshot.permitsMeasuredSwitch(snapshot.ownerGeneration, snapshot.routeRevision)) return
        val servers = repository.tunnelProfile.value?.servers ?: return
        val current = servers.firstOrNull { it.id == snapshot.serverId } ?: return
        val target = fastestOfKind(current, servers, System.currentTimeMillis(), includeCurrent = true) ?: return
        if (target.id == current.id) return
        if (!settings.automaticServer.value || !vpnController.switchAfterMeasurement(snapshot, target.id)) return
        mutableServerSwitches.tryEmit(MaintenanceSwitch(current.id, target.id))
    }

    /**
     * The best server of the same kind outside maintenance: Smart Auto for
     * regular servers, the fastest answering one for mobile servers.
     */
    internal suspend fun fastestOfKind(
        current: TunnelServer,
        servers: List<TunnelServer>,
        nowMs: Long,
        includeCurrent: Boolean,
    ): TunnelServer? {
        val mobile = current.isMobileServer()
        val pool = servers.filter {
            (includeCurrent || it.id != current.id) && it.isEligibleForAutomaticSelection(tsubasaSmartAutoEnabled()) &&
                it.isMobileServer() == mobile && !isProtocolDisabled(it) && !underMaintenance(it, nowMs)
        }
        if (pool.isEmpty()) return null
        val loadRefresh = scope.async { if (!mobile) refreshNodeLoad() }
        val measured = supervisorScope {
            pool.map { server -> async(Dispatchers.IO) { server.id to runCatching { ServerPinger.measure(server) }.getOrNull() } }
                .awaitAll()
        }.toMap()
        loadRefresh.await()
        if (!mobile) {
            // Moving a working connection only to a server that may be up.
            return smartAuto.rank(pool, measured).firstNotNullOfOrNull { ranked ->
                pool.firstOrNull { it.id == ranked.id }
                    ?.takeIf { measured[it.id] != null || !ServerPinger.silenceMeansDown(it) }
            }
        }
        val answering = pool.mapNotNull { server -> measured[server.id]?.let { server to it } }
        if (answering.isEmpty()) return null
        val advised = RemoteConfigPolicy.candidates(answering, protocolAdvice()) { it.first.telemetryProtocol().wire }
        return advised.minByOrNull { it.second }?.first
    }

    private suspend fun loadStored(): StoredRemoteConfig? = withContext(Dispatchers.IO) {
        runCatching {
            configFile.takeIf(File::isFile)?.readText()?.let(json::parseToJsonElement)
                ?.let(RemoteConfigPolicy::decodeStored)
        }.getOrNull()
    }

    private fun publishAnnouncements() {
        val dismissed = preferences.getStringSet(DISMISSED, emptySet()).orEmpty()
        val visible = RemoteConfigPolicy.visible(stored?.config, dismissed, System.currentTimeMillis())
        mutableAnnouncements.value = visible
        val notified = preferences.getStringSet(NOTIFIED, emptySet()).orEmpty()
        val fresh = visible.filter { it.notify && it.id !in notified }
        if (fresh.isEmpty()) return
        fresh.forEach(::postNotification)
        preferences.edit(commit = true) {
            putStringSet(NOTIFIED, rememberedIds(notified, fresh.map(AppAnnouncement::id)))
        }
    }

    /**
     * Stored sets have no order, so when the list grows too long the ids of
     * announcements the server no longer sends are dropped first.
     */
    private fun rememberedIds(existing: Set<String>, added: Collection<String>): Set<String> {
        val all = existing + added
        if (all.size <= MAX_REMEMBERED) return all
        val current = stored?.config?.announcements.orEmpty().map(AppAnnouncement::id).toSet()
        return (added + existing.filter { it in current }).toSet()
    }

    private fun postNotification(announcement: AppAnnouncement) {
        postMessage(NOTIFICATION_ID_BASE + (announcement.id.hashCode() and 0x3ff), announcement.title, announcement.body)
    }

    private fun postMessage(notificationId: Int, title: String, body: String) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_announcements),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = context.getString(R.string.notification_channel_announcements_desc) },
        )
        val launch = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, notificationId, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(AppIconArtwork.smallIcon(context, AppIconManager(context).current()))
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        runCatching { manager.notify(notificationId, notification) }
            .onFailure { AppLogger.w(TAG, "Could not show a message") }
    }

    /** One exchange with the account at a time; failures wait for the next attempt. */
    private suspend fun syncSettings() = syncMutex.withLock {
        if (!mutableSyncEnabled.value || repository.session.value != SessionStatus.Authenticated) return@withLock
        try {
            exchangeSettings()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLogger.w(TAG, "Settings sync failed: ${error.javaClass.simpleName}")
        }
    }

    private suspend fun exchangeSettings() {
        repeat(MAX_EXCHANGES) {
            val current = localValues()
            // Edits made since the last exchange; a first exchange takes the account's values.
            val baseline = loadSettings(BASELINE)
            var pending = loadSettings(PENDING).orEmpty()
            if (SettingsSyncPolicy.DNS_PROVIDER !in current) pending = pending - SettingsSyncPolicy.DNS_PROVIDER
            if (baseline != null) pending = pending + SettingsSyncPolicy.changes(baseline, current)
            saveSettings(PENDING, pending)
            val sent = pending
            var document = SettingsSyncPolicy.parseDocument(writeSyncedSettings(sent))
            if (document?.revision == 0L) {
                // Nothing saved for this account yet: this phone's settings become the shared ones.
                document = SettingsSyncPolicy.parseDocument(
                    writeSyncedSettings(SettingsSyncPolicy.portable(current)),
                )
            }
            checkNotNull(document) { "Invalid settings document" }
            if (!mutableSyncEnabled.value) return
            if (baseline?.containsKey(SettingsSyncPolicy.FAVORITE_NODES) != true) {
                joinFavorites(localValues(), document.settings)?.let { pending = pending + it }
            }
            val local = localValues()
            pending = SettingsSyncPolicy.withoutConfirmed(pending, sent) + SettingsSyncPolicy.changes(current, local)
            pending = pending + SettingsSyncPolicy.missingRemotely(local, document.settings)
                .filterKeys { it !in pending }
            applyRemote(SettingsSyncPolicy.remotePatch(local, document.settings, pending))
            saveSettings(PENDING, pending)
            saveSettings(BASELINE, localValues())
            val now = System.currentTimeMillis()
            lastSyncAtMs = now
            preferences.edit { putLong(SYNCED_AT, now) }
            mutableSyncedAt.value = now
            if (pending.isEmpty()) return
        }
    }

    private fun canSyncDnsProvider(): Boolean =
        flagEnabled(SettingsSyncPolicy.DNS_PROVIDER_FLAG) && stored?.fetchedAtMs != dnsProviderSyncRejectedAtMs

    private suspend fun writeSyncedSettings(changes: SyncedSettings): JsonElement {
        val allowed = if (canSyncDnsProvider()) changes else changes - SettingsSyncPolicy.DNS_PROVIDER
        if (allowed.isEmpty()) return repository.syncedSettings()
        return try {
            repository.updateSyncedSettings(allowed)
        } catch (error: ApiException.Rejected) {
            if (error.code != "invalid_request_body" || error.status != 400 || SettingsSyncPolicy.DNS_PROVIDER !in allowed) throw error
            // The settings API may have been rolled back before the configuration cache expires.
            dnsProviderSyncRejectedAtMs = stored?.fetchedAtMs
            val compatible = allowed - SettingsSyncPolicy.DNS_PROVIDER
            if (compatible.isEmpty()) repository.syncedSettings() else repository.updateSyncedSettings(compatible)
        }
    }

    private fun applyRemote(patch: SyncedSettings) {
        if (patch.isEmpty()) return
        var reconfigure = false
        SettingsSyncPolicy.routingPreset(patch[SettingsSyncPolicy.ROUTING_MODE])?.let {
            settings.setRoutingPreset(it)
            reconfigure = true
        }
        if (SHARE_FAVORITES) patch[SettingsSyncPolicy.FAVORITE_NODES]?.content?.let(settings::setFavoriteNodes)
        if (LIVE_ENABLED) patch[SettingsSyncPolicy.SHARE_PRESENCE]?.booleanOrNull?.let(settings::setSharePresence)
        patch[SettingsSyncPolicy.AUTOMATIC_SERVER]?.booleanOrNull?.let(settings::setAutomaticServer)
        patch[SettingsSyncPolicy.AUTO_RECONNECT]?.booleanOrNull?.let(settings::setAutoHealingEnabled)
        patch[SettingsSyncPolicy.KILL_SWITCH]?.booleanOrNull?.let(settings::setKillSwitchEnabled)
        patch[SettingsSyncPolicy.USE_DOH]?.booleanOrNull?.let {
            settings.setUseDoh(it)
            reconfigure = true
        }
        SettingsSyncPolicy.dnsProvider(patch[SettingsSyncPolicy.DNS_PROVIDER])?.let {
            if (canSyncDnsProvider() && settings.applySyncedDnsProvider(it)) reconfigure = true
        }
        if (patch.keys.any(SettingsSyncPolicy.ANTI_DPI_KEYS::contains)) {
            val merged = localValues() + patch
            val enabled = merged.getValue(SettingsSyncPolicy.ANTI_DPI_ENABLED).boolean
            val packets = merged.getValue(SettingsSyncPolicy.ANTI_DPI_PACKETS).content
            val length = merged.getValue(SettingsSyncPolicy.ANTI_DPI_LENGTH).content
            val interval = merged.getValue(SettingsSyncPolicy.ANTI_DPI_INTERVAL).content
            settings.applySyncedAntiDpi(
                SettingsSyncPolicy.antiDpiPreset(enabled, packets, length, interval), packets, length, interval,
            )
            reconfigure = true
        }
        if (reconfigure && vpnController.state.value.state == VpnConnectionState.CONNECTED) vpnController.reconfigure()
        AppLogger.i(TAG, "Settings synced from the account: ${patch.keys.joinToString()}")
    }

    /**
     * The first exchange that includes this phone's favourites keeps those of
     * both sides: their union is applied here and returned for upload when it
     * differs. Before this phone has a list, the account's becomes its own.
     */
    private fun joinFavorites(local: SyncedSettings, remote: SyncedSettings): SyncedSettings? {
        if (!SHARE_FAVORITES) return null
        val key = SettingsSyncPolicy.FAVORITE_NODES
        val theirs = remote[key]?.content ?: return null
        val mine = local[key]?.content
        if (mine == null) {
            settings.setFavoriteNodes(theirs)
            return null
        }
        if (mine == theirs) return null
        val joined = FavoriteNodes.union(mine, theirs)
        settings.setFavoriteNodes(joined)
        return if (joined == theirs) null else mapOf(key to JsonPrimitive(joined))
    }

    private suspend fun reconcileFavorites(servers: List<TunnelServer>) = favoritesMutex.withLock {
        val stored = settings.favoriteNodes.value
        val state = FavoriteNodes.State(FavoriteNodes.parse(stored), settings.favoriteReconciledLocal())
        val local = settings.favoriteServerIds.value
        val result = FavoriteNodes.reconcile(state, local, FavoriteNodes.serversByNode(servers))
        val nodes = FavoriteNodes.canonical(result.state.nodes)
        if (nodes == stored && result.local == local && result.state.reconciledLocal == state.reconciledLocal) {
            return@withLock
        }
        settings.applyFavoriteReconcile(result.local, nodes, result.state.reconciledLocal)
    }

    /**
     * Keeps the live event stream open (docs/app-platform.md "Live events").
     * A silent connection ends by the read timeout; failures back off.
     */
    private suspend fun runEventStream() {
        var failures = 0
        while (currentCoroutineContext().isActive) {
            var received = false
            try {
                val connection = repository.openEvents()
                try {
                    coroutineScope {
                        // A blocked read only ends when the connection closes.
                        val closer = launch {
                            try { awaitCancellation() } finally { connection.disconnect() }
                        }
                        withContext(Dispatchers.IO) {
                            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                                val parser = EventStreamParser()
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.length > MAX_EVENT_LINE) break
                                    parser.line(line)?.let { event ->
                                        received = true
                                        onLiveEvent(event)
                                    }
                                }
                            }
                        }
                        closer.cancel()
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: ApiException.Unauthorized) {
                refreshAccountQuietly()
                if (repository.session.value != SessionStatus.Authenticated) return
            } catch (error: Exception) {
                AppLogger.d(TAG, "Event stream ended: ${error.javaClass.simpleName}")
            }
            failures = if (received) 0 else failures + 1
            delay(PresencePolicy.retryDelayMs(failures, Random.nextDouble()))
        }
    }

    private fun onLiveEvent(event: LiveEvent) {
        when (event) {
            LiveEvent.READY, LiveEvent.RESYNC -> {
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                val runHeavySync = event == LiveEvent.RESYNC ||
                    lastReadySyncElapsedMs == 0L ||
                    nowElapsed - lastReadySyncElapsedMs >= READY_HEAVY_SYNC_DEDUPE_MS
                if (runHeavySync) lastReadySyncElapsedMs = nowElapsed
                scope.launch {
                    if (runHeavySync) {
                        refreshConfig()
                        applyServiceRoutes()
                        syncSettings()
                        refreshAccountQuietly()
                    }
                    refreshApprovals()
                    refreshNotices()
                }
                drop?.refresh()
            }
            LiveEvent.NOTIFICATIONS -> scope.launch { refreshNotices() }
            LiveEvent.APPROVALS -> scope.launch { refreshApprovals() }
            LiveEvent.SETTINGS -> scope.launch { syncSettings() }
            LiveEvent.CONFIG -> scope.launch { refreshConfig(); applyServiceRoutes() }
            LiveEvent.DEVICES -> {
                scope.launch { refreshAccountQuietly() }
                drop?.refresh()
            }
            LiveEvent.RULES -> scope.launch { applyAccountRules() }
            LiveEvent.SERVICE_ROUTES -> scope.launch { applyServiceRoutes() }
            LiveEvent.TSUBASA -> scheduleTsubasaRevisionSync()
            LiveEvent.DROP -> drop?.refresh()
            LiveEvent.PRESENCE, LiveEvent.COMMANDS -> Unit
        }
        remote?.onEvent(event)
    }

    /**
     * The account's rules changed, here, in the cabinet or on another device.
     * The server folds them into the tunnel profile: fetch it and, while the
     * VPN runs, apply it when the routing it carries changed.
     */
    private suspend fun applyAccountRules() = rulesMutex.withLock {
        if (repository.session.value != SessionStatus.Authenticated) return@withLock
        val before = RuleRoutingKey.of(repository.tunnelProfile.value)
        try {
            val refresher = profileRefresher
            if (refresher != null) {
                refresher()
            } else {
                val subscriptionId = settings.selectedSubscriptionId.value
                    ?: repository.tunnelProfile.value?.subscriptionId
                    ?: return@withLock
                repository.prepareTunnel(subscriptionId)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLogger.d(TAG, "Rules refresh failed: ${error.javaClass.simpleName}")
            return@withLock
        }
        val after = RuleRoutingKey.of(repository.tunnelProfile.value)
        if (after != before && vpnController.state.value.state == VpnConnectionState.CONNECTED) {
            vpnController.reconfigure()
        }
    }

    /** A dedicated event never reloads or reconnects an active whitelist-bypass transport. */
    internal suspend fun applyServiceRoutes() = rulesMutex.withLock {
        val snapshot = vpnController.state.value
        if (snapshot.state != VpnConnectionState.CONNECTED) return@withLock
        val profile = repository.tunnelProfile.value ?: return@withLock
        val selected = profile.servers.firstOrNull { it.id == snapshot.serverId } ?: return@withLock
        if (selected.isMobileServer()) return@withLock
        fun current(): Boolean = vpnController.state.value.let {
            it.state == VpnConnectionState.CONNECTED && it.ownerGeneration == snapshot.ownerGeneration &&
                it.subscriptionId == profile.subscriptionId && it.serverId == selected.id && it.mainSelectionCertain
        }
        if (!current()) return@withLock
        try {
            val before = snapshot.serviceRouteFingerprint
            val policy = repository.refreshServiceRoutes(profile, selected, flagEnabled("service_routes"), ::current)
            if (policy == null) {
                if (selected.engine == TunnelEngineKind.LEVIK_TSUBASA &&
                    repository.serviceRouteState.value == "unsupported" &&
                    repository.serviceRouteDetail.value == "tsubasa_not_supported" &&
                    current()
                ) {
                    vpnController.disconnect(
                        com.leviknet.vpn.core.telemetry.SessionEnd(
                            com.leviknet.vpn.core.telemetry.EndBy.SYSTEM,
                            "service_routes_required",
                        ),
                    )
                }
                return@withLock
            }
            if (!current()) return@withLock
            if (policy.fingerprint != before && (policy.rules.isNotEmpty() || before != null)) {
                vpnController.reconfigureServiceRoutes(snapshot)
            } else {
                repository.acknowledgeUnchangedServiceRoutes(policy)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            AppLogger.d(TAG, "Service route update remains pending")
        }
    }

    /**
     * Fetches the sign-ins waiting for approval. A new one posts a notification
     * while the app is not on the screen; on the screen it shows a dialog.
     */
    suspend fun refreshApprovals() = approvalsMutex.withLock {
        if (!LIVE_ENABLED || repository.session.value != SessionStatus.Authenticated) return@withLock
        val fresh = try {
            repository.pendingApprovals()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLogger.d(TAG, "Pending approvals failed: ${error.javaClass.simpleName}")
            return@withLock
        }
        val known = mutableApprovals.value.map(PendingApproval::id).toSet()
        mutableApprovals.value = fresh
        val pending = fresh.map(PendingApproval::id).toSet()
        (known - pending).forEach(::cancelApprovalNotification)
        if (!foreground.value) fresh.filter { it.id !in known }.forEach(::postApprovalNotification)
        scheduleApprovalExpiry(fresh)
    }

    /** True when the sign-in was approved, false when it was declined. */
    suspend fun answerApproval(id: String, number: Int?): Boolean {
        val approval = mutableApprovals.value.firstOrNull { it.id == id }
        require(approval != null && LoginApproval.isAnswer(approval, number)) { "Unknown sign-in approval" }
        try {
            return repository.decideApproval(id, number)
        } finally {
            mutableApprovals.value = mutableApprovals.value.filterNot { it.id == id }
            cancelApprovalNotification(id)
            scope.launch { refreshApprovals() }
        }
    }

    /** Drops each request when it expires, even without another event. */
    private fun scheduleApprovalExpiry(approvals: List<PendingApproval>) {
        approvalsExpiry?.cancel()
        val next = approvals.minOfOrNull(PendingApproval::expiresAt) ?: return
        val waitMs = Duration.between(Instant.now(), next).toMillis().coerceAtLeast(0L) + APPROVAL_EXPIRY_SLACK_MS
        approvalsExpiry = scope.launch {
            delay(waitMs)
            refreshApprovals()
        }
    }

    /**
     * Takes the account's due notices, docs/app-platform.md "Notifications",
     * and shows each once. Taking them is what keeps Telegram from repeating them.
     */
    private suspend fun refreshNotices() = noticesMutex.withLock {
        if (repository.session.value != SessionStatus.Authenticated) return@withLock
        val notices = try {
            AccountNotices.parse(repository.takeNotifications()["notifications"])
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLogger.d(TAG, "Notifications unavailable: ${error.javaClass.simpleName}")
            return@withLock
        }
        for (notice in notices) {
            if (!shownNotices.add(notice.id)) continue
            if (shownNotices.size > MAX_REMEMBERED) shownNotices.remove(shownNotices.first())
            postNotice(notice)
        }
    }

    private fun postNotice(notice: AccountNotice) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                ACCOUNT_CHANNEL_ID,
                context.getString(R.string.notification_channel_account),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = context.getString(R.string.notification_channel_account_desc) },
        )
        val notificationId = ACCOUNT_NOTIFICATION_ID_BASE + (notice.id.hashCode() and 0xff)
        val open = Intent(context, AccountNoticeActivity::class.java).apply {
            action = AccountNotices.ACTION_OPEN
            putExtra(AccountNotices.EXTRA_TARGET, notice.target.name)
        }
        val pendingIntent = PendingIntent.getActivity(
            context, notificationId, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, ACCOUNT_CHANNEL_ID)
            .setSmallIcon(AppIconArtwork.smallIcon(context, AppIconManager(context).current()))
            .setContentTitle(notice.title)
            .setContentText(notice.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        runCatching { manager.notify(notificationId, notification) }
            .onFailure { AppLogger.w(TAG, "Could not show a notice") }
    }

    private fun forgetApprovals() {
        approvalsExpiry?.cancel()
        mutableApprovals.value.forEach { cancelApprovalNotification(it.id) }
        mutableApprovals.value = emptyList()
    }

    private fun approvalNotificationId(id: String) = APPROVAL_NOTIFICATION_ID_BASE + (id.hashCode() and 0xff)

    private fun postApprovalNotification(approval: PendingApproval) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                APPROVAL_CHANNEL_ID,
                context.getString(R.string.notification_channel_sign_in),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { description = context.getString(R.string.notification_channel_sign_in_desc) },
        )
        val launch = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val notificationId = approvalNotificationId(approval.id)
        val pendingIntent = PendingIntent.getActivity(
            context, notificationId, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = context.getString(R.string.approval_notification_body, approval.platformLabel, approval.deviceName)
        val notification = NotificationCompat.Builder(context, APPROVAL_CHANNEL_ID)
            .setSmallIcon(AppIconArtwork.smallIcon(context, AppIconManager(context).current()))
            .setContentTitle(context.getString(R.string.approval_notification_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setTimeoutAfter(Duration.between(Instant.now(), approval.expiresAt).toMillis().coerceAtLeast(1L))
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        runCatching { manager.notify(notificationId, notification) }
            .onFailure { AppLogger.w(TAG, "Could not show a sign-in approval") }
    }

    private fun cancelApprovalNotification(id: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(approvalNotificationId(id)) }
    }

    private suspend fun refreshAccountQuietly() {
        try {
            repository.refreshAccount()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLogger.d(TAG, "Account refresh after an event failed: ${error.javaClass.simpleName}")
        }
    }

    /** Reports on every change of what the devices page shows, and every two minutes. */
    private suspend fun runPresence() {
        combine(
            vpnController.state
                .map { Triple(it.state, it.serverId, it.serverCountryCode) }
                .distinctUntilChanged(),
            repository.tunnelProfile,
            settings.sharePresence,
        ) { (state, serverId, countryCode), profile, share ->
            if (share) {
                PresencePolicy.report(
                    VpnSnapshot(state = state, serverId = serverId, serverCountryCode = countryCode),
                    profile?.servers.orEmpty(),
                )
            } else {
                null
            }
        }.distinctUntilChanged().collectLatest { report ->
            delay(PRESENCE_DEBOUNCE_MS)
            if (report == null) {
                withdrawPresence()
                return@collectLatest
            }
            while (true) {
                try {
                    sentPresence = if (repository.reportPresence(report)) report else null
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    AppLogger.d(TAG, "Presence report failed: ${error.javaClass.simpleName}")
                }
                delay(PresencePolicy.REFRESH_MS)
            }
        }
    }

    private fun forgetSyncState() {
        lastSyncAtMs = 0L
        lastReadySyncElapsedMs = 0L
        preferences.edit(commit = true) {
            remove(PENDING)
            remove(BASELINE)
            remove(SYNCED_AT)
        }
        mutableSyncedAt.value = null
    }

    private fun localValues(): SyncedSettings = SettingsSyncPolicy.encode(
        LocalSyncedValues(
            routing = settings.routingPreset.value,
            automaticServer = settings.automaticServer.value,
            autoReconnect = settings.autoHealingEnabled.value,
            killSwitch = settings.killSwitchEnabled.value,
            useDoh = settings.useDoh.value,
            dnsProvider = settings.dnsProvider.value.takeIf { canSyncDnsProvider() },
            antiDpiEnabled = settings.antiDpiEnabled.value,
            antiDpiPackets = settings.antiDpiPackets.value,
            antiDpiLength = settings.antiDpiLength.value,
            antiDpiInterval = settings.antiDpiInterval.value,
            favoriteNodes = if (SHARE_FAVORITES) settings.favoriteNodes.value else null,
            sharePresence = if (LIVE_ENABLED) settings.sharePresence.value else null,
        ),
    )

    private fun loadSettings(key: String): SyncedSettings? = preferences.getString(key, null)?.let { raw ->
        runCatching { SettingsSyncPolicy.parseSettings(json.parseToJsonElement(raw)) }.getOrNull()
    }

    private fun saveSettings(key: String, value: SyncedSettings) {
        preferences.edit { putString(key, JsonObject(value).toString()) }
    }

    private enum class LiveStreamMode { OFFLINE, ONLINE, SCREEN_OFF_SUSPENDED }

    private companion object {
        const val TAG = "AppPlatform"
        const val PREFERENCES_NAME = "levik_app_platform"
        const val CONFIG_FILE = "remote-config.json"
        const val SYNC_ENABLED = "settings_sync_enabled"
        const val SYNCED_AT = "settings_synced_at"
        const val PENDING = "settings_sync_pending"
        const val BASELINE = "settings_sync_baseline"
        const val SALT = "rollout_salt"
        const val DISMISSED = "dismissed_announcements"
        const val NOTIFIED = "notified_announcements"
        const val CHANNEL_ID = "levik_announcements"
        const val NOTIFICATION_ID_BASE = 3000
        const val APPROVAL_CHANNEL_ID = "levik_sign_in"
        const val APPROVAL_NOTIFICATION_ID_BASE = 5000
        const val ACCOUNT_CHANNEL_ID = "levik_account"
        const val ACCOUNT_NOTIFICATION_ID_BASE = 5500
        const val APPROVAL_EXPIRY_SLACK_MS = 1_000L
        const val MAINTENANCE_NOTIFICATION_ID = 5300
        const val READY_HEAVY_SYNC_DEDUPE_MS = 10 * 60_000L
        const val NODE_LOAD_MAX_AGE_MS = 2 * 60_000L
        const val NODE_LOAD_WAIT_MS = 1_500L
        const val MAX_REMEMBERED = 200
        const val MAX_EXCHANGES = 2
        const val DEFAULT_REFRESH_S = 15 * 60L
        const val SETTINGS_PUSH_DELAY_MS = 1_500L
        const val SETTINGS_SYNC_INTERVAL_MS = 30 * 60 * 1_000L
        val SALT_PATTERN = Regex("^[0-9a-f]{32}$")

        /** Play builds keep favourites on the phone; their data declaration does not cover them. */
        val SHARE_FAVORITES = !BuildConfig.IS_PLAY_DISTRIBUTION

        /** Live events and presence are part of the Direct build only. */
        val LIVE_ENABLED = !BuildConfig.IS_PLAY_DISTRIBUTION

        /** Moving off servers before their maintenance is part of the Direct build only. */
        val MAINTENANCE_ENABLED = !BuildConfig.IS_PLAY_DISTRIBUTION

        /** The remote is part of the Direct build only. */
        val REMOTE_ENABLED = !BuildConfig.IS_PLAY_DISTRIBUTION

        /** Levik Home is part of the Direct build only. */
        val HOME_ENABLED = !BuildConfig.IS_PLAY_DISTRIBUTION
        const val PRESENCE_DEBOUNCE_MS = 1_500L
        const val MAX_EVENT_LINE = 4_096
        val INACTIVE_TUNNEL = setOf(VpnConnectionState.DISCONNECTED, VpnConnectionState.ERROR)
    }
}

/**
 * Anonymous requests to the website: no cookies, credentials or identifiers,
 * only the platform and version. Bound to the physical network when one is
 * given, so the server sees the user's operator rather than a Levik node.
 */
class RemoteConfigClient(private val version: String) {
    private val baseClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .cache(null)
        .build()

    private val networkClientLock = Any()
    private var cachedNetworkHandle: Long? = null
    private var cachedNetworkClient: OkHttpClient? = null

    private fun clientFor(network: Network?, timeoutMs: Int): OkHttpClient {
        val root = if (network == null) {
            baseClient
        } else {
            val handle = network.networkHandle
            synchronized(networkClientLock) {
                val existing = cachedNetworkClient
                if (existing != null && cachedNetworkHandle == handle) {
                    existing
                } else {
                    baseClient.newBuilder()
                        .socketFactory(network.socketFactory)
                        .dns { host -> network.getAllByName(host).toList() }
                        .build()
                        .also {
                            cachedNetworkHandle = handle
                            cachedNetworkClient = it
                        }
                }
            }
        }
        return root.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .build()
    }

    suspend fun fetch(network: Network?): Pair<JsonElement, RemoteConfig>? = withContext(Dispatchers.IO) {
        for (origin in ServiceEndpoints.current().apiOrigins) {
            val reply = runCatching { request(URL("$origin/api/app/v1/config"), network) }.getOrNull() ?: continue
            val (status, text) = reply
            // A host that does not serve the config yet: ask the next one.
            if (status == 404) continue
            // A rejected request would be rejected by the other domains too.
            if (status in 400..499) return@withContext null
            if (status != 200 || text == null) continue
            val response = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return@withContext null
            return@withContext RemoteConfigPolicy.parse(response)?.let { response to it }
        }
        null
    }

    /**
     * The live node load, docs/app-platform.md "Node load"; null when no host
     * answered. [etag] makes an unchanged answer a few bytes.
     */
    suspend fun load(network: Network?, etag: String?): LiveLoadAnswer? = withContext(Dispatchers.IO) {
        for (origin in ServiceEndpoints.current().apiOrigins) {
            val headers = etag?.takeIf(LiveLoadPolicy.ETAG::matches)?.let { mapOf("If-None-Match" to it) }.orEmpty()
            val reply = runCatching { request(URL("$origin/api/app/v1/load"), network, headers, LOAD_TIMEOUT_MS, 128 * 1024) }.getOrNull()
                ?: continue
            val (status, text) = reply
            if (status == 304) return@withContext LiveLoadAnswer.Same
            if (status == 429 || status == 503 && reply.retryAfter != null) return@withContext LiveLoadAnswer.RetryLater(
                LiveLoadPolicy.retryAfterMs(reply.retryAfter, System.currentTimeMillis()),
            )
            // An older website: the configuration's node load still works meanwhile.
            if (status == 404) return@withContext LiveLoadAnswer.Unsupported
            if (status in 400..499) return@withContext null
            if (status != 200 || text == null) continue
            val response = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return@withContext null
            return@withContext LiveLoadPolicy.parse(response, reply.etag)
        }
        null
    }

    /** "It's not the VPN": what the website knows about the caller's operator and Levik's servers. */
    suspend fun diagnose(network: Network?): DiagnoseReport? = withContext(Dispatchers.IO) {
        for (origin in ServiceEndpoints.current().apiOrigins) {
            val reply = runCatching { request(URL("$origin/api/app/v1/diagnose"), network) }.getOrNull() ?: continue
            val (status, text) = reply
            if (status == 404) continue
            if (status in 400..499) return@withContext null
            if (status != 200 || text == null) continue
            return@withContext runCatching { DIAGNOSE_JSON.decodeFromString<DiagnoseReport>(text) }.getOrNull()
        }
        null
    }

    private data class Reply(val status: Int, val text: String?, val etag: String? = null, val retryAfter: String? = null)

    private fun request(
        url: URL,
        network: Network?,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = TIMEOUT_MS,
        maxResponseBytes: Int = MAX_RESPONSE_BYTES,
    ): Reply {
        val requestBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("X-Levik-Client", "android/$version")
        headers.forEach(requestBuilder::header)
        val client = clientFor(network, timeoutMs)
        return client.newCall(requestBuilder.build()).execute().use { response ->
            val status = response.code
            if (status != 200) return Reply(status, null, retryAfter = response.header("Retry-After"))
            val text = response.body.byteStream().use { input ->
                val buffer = ByteArray(maxResponseBytes + 1)
                var size = 0
                while (size < buffer.size) {
                    val count = input.read(buffer, size, buffer.size - size)
                    if (count < 0) break
                    size += count
                }
                if (size > maxResponseBytes) null else String(buffer, 0, size, Charsets.UTF_8)
            }
            Reply(status, text, response.header("ETag"))
        }
    }

    private companion object {
        const val TIMEOUT_MS = 15_000

        /** The load is asked for right before connecting; a slow answer serves the next choice. */
        const val LOAD_TIMEOUT_MS = 8_000
        const val MAX_RESPONSE_BYTES = 64 * 1024
        val DIAGNOSE_JSON = Json { ignoreUnknownKeys = true }
    }
}

private const val CONFIG_SCREEN_OFF_REFRESH_MS = 60 * 60_000L
private const val TSUBASA_NON_ADVANCING_REV_COOLDOWN_MS = 15 * 60_000L

internal fun configRefreshWaitMs(
    baseMs: Long,
    interactive: Boolean,
    foreground: Boolean,
): Long = if (!interactive && !foreground) maxOf(baseMs, CONFIG_SCREEN_OFF_REFRESH_MS) else baseMs

internal fun shouldSkipTsubasaRevisionSync(
    announcedRevision: Long?,
    lastAttemptedRevision: Long,
    elapsedSinceAttemptMs: Long,
    interactive: Boolean,
    foreground: Boolean,
    tsubasaActive: Boolean,
    cooldownMs: Long = TSUBASA_NON_ADVANCING_REV_COOLDOWN_MS,
): Boolean {
    if (!interactive && !foreground && !tsubasaActive) return true
    if (announcedRevision != null && announcedRevision > 0L &&
        announcedRevision == lastAttemptedRevision &&
        elapsedSinceAttemptMs < cooldownMs
    ) return true
    return false
}

/**
 * Computes how long the maintenance/overload scheduler should sleep before its next check.
 * Returns null when nothing is pending and the loop can suspend until woken by an event.
 */
internal fun nextMaintenanceCheckDelayMs(
    nowMs: Long,
    windows: List<MaintenanceWindow>,
    connectedNodeId: String?,
    legacyOverloadActive: Boolean,
    currentNodeFull: Boolean,
    interactive: Boolean,
    foreground: Boolean = true,
): Long? {
    var earliestMs: Long? = null
    fun consider(delayMs: Long) {
        val clamped = delayMs.coerceAtLeast(1_000L)
        earliestMs = if (earliestMs == null) clamped else minOf(earliestMs!!, clamped)
    }

    if (connectedNodeId != null && ServerMaintenance.windowFor(windows, connectedNodeId, nowMs) != null) {
        consider(15_000L)
    } else {
        for (window in windows) {
            val leadAt = window.startsAtMs - ServerMaintenance.LEAD_MS
            if (connectedNodeId == window.nodeId && leadAt > nowMs) {
                consider(leadAt - nowMs)
            }
            if (window.endsAtMs > nowMs) {
                consider(window.endsAtMs - nowMs)
            }
        }
    }

    if (legacyOverloadActive) {
        when {
            currentNodeFull -> consider(LiveLoadPolicy.FULL_RECHECK_MS)
            interactive -> consider(LiveLoadPolicy.connectedIntervalMs(foreground))
        }
    }

    return earliestMs
}
