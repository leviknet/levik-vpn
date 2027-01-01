package com.leviknet.vpn

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.TelephonyManager
import com.leviknet.vpn.core.drop.AndroidDropFolders
import com.leviknet.vpn.core.drop.ContentDropSources
import com.leviknet.vpn.core.drop.DropEngine
import com.leviknet.vpn.core.drop.KeystoreDropIdentity
import com.leviknet.vpn.core.drop.RepositoryDropApi
import com.leviknet.vpn.core.drop.SecureDropSecrets
import com.leviknet.vpn.core.network.AllowlistProbeCatalogStore
import com.leviknet.vpn.core.network.AllowlistScopeMemory
import com.leviknet.vpn.core.network.AppAttestationPolicy
import com.leviknet.vpn.core.network.CensorshipRadarWorker
import com.leviknet.vpn.core.network.MobileApiClient
import com.leviknet.vpn.core.network.RequestSigner
import com.leviknet.vpn.core.network.ServiceEndpointsStore
import com.leviknet.vpn.core.network.WhitelistMapReporter
import com.leviknet.vpn.core.network.WhitelistMapWorker
import com.leviknet.vpn.core.network.WhitelistDetector
import com.leviknet.vpn.core.platform.AppCatalogPolicy
import com.leviknet.vpn.core.platform.AppAdBlockCatalogPolicy
import com.leviknet.vpn.core.platform.AppAdBlockCatalog
import com.leviknet.vpn.core.platform.AppCatalogStore
import com.leviknet.vpn.core.platform.PowerStateMonitor
import com.leviknet.vpn.core.platform.SignedCatalog
import com.leviknet.vpn.core.platform.SignedMirroredAssetStore
import com.leviknet.vpn.core.platform.SignedRoutingCatalog
import com.leviknet.vpn.core.platform.SignedRoutingCatalogPolicy
import com.leviknet.vpn.core.network.createAppAttestationProvider
import com.leviknet.vpn.core.security.DeviceIdentity
import com.leviknet.vpn.core.security.HybridProfileDecryptor
import com.leviknet.vpn.core.security.SecureFileStore
import com.leviknet.vpn.core.security.TrialDeviceBinding
import com.leviknet.vpn.core.telemetry.ConnectionTelemetry
import com.leviknet.vpn.core.telemetry.HttpTelemetryTransport
import com.leviknet.vpn.core.telemetry.androidTelemetryClient
import com.leviknet.vpn.core.telemetry.processExitResolver
import com.leviknet.vpn.core.update.createAppUpdateManager
import com.leviknet.vpn.data.AppRepository
import com.leviknet.vpn.data.AppAdBlockMode
import com.leviknet.vpn.data.AppSettings
import com.leviknet.vpn.data.TrafficHistoryStore
import com.leviknet.vpn.vpn.RussianRoutingData
import com.leviknet.vpn.vpn.LteRoutingData
import com.leviknet.vpn.vpn.VpnController
import com.leviknet.vpn.vpn.WifiAutoConnectMonitor
import com.leviknet.vpn.vpn.XrayRuntime
import com.leviknet.vpn.vpn.TunnelEngineKind
import com.leviknet.vpn.vpn.TunnelProfilePreparer
import com.leviknet.vpn.vpn.createTunnelEngineRegistry
import com.leviknet.vpn.core.logger.AppLogger
import com.leviknet.vpn.core.network.NetworkDiagnostics
import com.leviknet.vpn.core.network.SupportNoteClient
import java.io.File
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

class AppContainer(application: Application) {
    val appContext: android.content.Context = application.applicationContext
    val nativeCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
        isLenient = true
    }

    val deviceIdentity = DeviceIdentity()
    private val trialDeviceBinding = TrialDeviceBinding(application)
    val secureStore = SecureFileStore(application)
    val settings = AppSettings(application)
    val russianRoutingData = RussianRoutingData(application)
    val lteRoutingData = LteRoutingData(application)
    val xrayRuntime = XrayRuntime(
        json, com.leviknet.vpn.vpn.AndroidProcessFinder(application), android.os.Build.VERSION.SDK_INT.toLong(),
    )
    val tunnelEngineRegistry = createTunnelEngineRegistry(
        xrayRuntime = xrayRuntime,
        nativeLibraryDir = application.applicationInfo.nativeLibraryDir.orEmpty(),
        appContext = application,
    )
    private val tsubasaHost = tunnelEngineRegistry.tsubasaHost()

    private fun tsubasaProfileHeaders(): Map<String, String> {
        val host = tsubasaHost ?: return emptyMap()
        if (!host.isEnabled() || !host.hasRunnableModule()) return emptyMap()
        val generations = host.advertisedGenerations()
        return buildMap {
            put("X-Levik-Tsubasa", "1")
            if (generations.isNotEmpty()) {
                put("X-Levik-Tsubasa-Generations", generations.joinToString(","))
            }
        }
    }
    val whitelistMapReporter = WhitelistMapReporter(application, settings)
    val telemetryTransport = HttpTelemetryTransport()
    val connectionTelemetry = ConnectionTelemetry(
        directory = File(application.noBackupFilesDir, "telemetry"),
        client = androidTelemetryClient(BuildConfig.VERSION_NAME),
        transport = telemetryTransport,
        scope = nativeCleanupScope,
        interruptedEnd = processExitResolver(application),
    )
    /** Signed, self-learning allowlist probe sets, docs/whitelist-probes.md. */
    val allowlistProbes = AllowlistProbeCatalogStore(File(application.noBackupFilesDir, "allowlist-probes.json"))
    val allowlistScopes = AllowlistScopeMemory(File(application.noBackupFilesDir, "allowlist-scope.json"))

    /** MCC+MNC of the serving mobile network; needs no permission. */
    fun mobileOperatorCode(): String? = runCatching {
        appContext.getSystemService(TelephonyManager::class.java)?.networkOperator
    }.getOrNull()?.takeIf { it.isNotBlank() }

    val whitelistDetector = WhitelistDetector(
        context = application,
        catalog = allowlistProbes::current,
        scopeOf = { network ->
            // The region is known for mobile data only; Wi-Fi keeps the national set.
            if (whitelistDetectorIsCellular(network)) allowlistScopes.scopeFor(mobileOperatorCode()) else null
        },
    ) { diagnostic ->
        connectionTelemetry.record { it.whitelistDetection(diagnostic) }
    }

    private fun whitelistDetectorIsCellular(network: Network): Boolean =
        appContext.getSystemService(ConnectivityManager::class.java)
            ?.getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true

    /** Signed list of Levik hosts; read before the first request. */
    private val serviceEndpoints = ServiceEndpointsStore(File(application.noBackupFilesDir, "service-endpoints.json"))
        .also { it.load() }

    /** Signed catalog of apps by meaning; Direct builds offer to let banks bypass the VPN. */
    val appCatalog = AppCatalogStore(
        file = File(application.noBackupFilesDir, "app-catalog.json"),
        builtIn = {
            runCatching {
                val assets = application.assets
                SignedCatalog(
                    body = assets.open(AppCatalogPolicy.FILE_NAME).use { it.readBytes() },
                    signature = assets.open("${AppCatalogPolicy.FILE_NAME}.sig").use { it.readBytes() }.toString(Charsets.UTF_8),
                )
            }.getOrNull()
        },
    )

    internal val appAdBlockCatalog = SignedMirroredAssetStore(
        file = File(application.noBackupFilesDir, "app-ad-block.json"),
        name = AppAdBlockCatalogPolicy.FILE_NAME,
        maxBytes = AppAdBlockCatalogPolicy.MAX_BYTES,
        verify = { AppAdBlockCatalogPolicy.verify(it.body, it.signature) },
        sequenceOf = AppAdBlockCatalog::sequence,
        usableAt = AppAdBlockCatalog::usableAt,
        builtIn = {
            runCatching {
                val name = AppAdBlockCatalogPolicy.FILE_NAME
                SignedCatalog(
                    application.assets.open(name).use { it.readBytes() },
                    application.assets.open("$name.sig").use { it.readBytes() }.decodeToString(),
                )
            }.getOrNull()
        },
    )

    internal val signedRoutingCatalog = SignedMirroredAssetStore(
        file = File(application.noBackupFilesDir, "signed-routing.json"),
        name = SignedRoutingCatalogPolicy.FILE_NAME,
        maxBytes = SignedRoutingCatalogPolicy.MAX_BYTES,
        verify = { SignedRoutingCatalogPolicy.verify(it.body, it.signature) },
        sequenceOf = SignedRoutingCatalog::sequence,
        usableAt = SignedRoutingCatalog::usableAt,
    )

    private val requestSigner = RequestSigner(deviceIdentity)
    private val attestationProvider = createAppAttestationProvider(
        application,
        BuildConfig.PLAY_INTEGRITY_CLOUD_PROJECT_NUMBER
            .takeIf { it > 0L },
    )
    val apiClient = MobileApiClient(
        baseUrl = BuildConfig.CABINET_BASE_URL,
        signer = requestSigner,
        attestationProvider = attestationProvider,
        requireAttestation = AppAttestationPolicy.requiresIntegrity(
            playIntegrityEnabled = BuildConfig.PLAY_INTEGRITY_ENABLED,
            isDebugBuild = BuildConfig.DEBUG,
        ),
        json = json,
        refreshEndpoints = { serviceEndpoints.refresh(ENDPOINTS_RETRY_MS) },
        tsubasaProfileHeadersProvider = ::tsubasaProfileHeaders,
    )
    val updateManager = createAppUpdateManager(application)
    private val profileDecryptor = HybridProfileDecryptor(deviceIdentity)

    val repository = AppRepository(
        apiClient = apiClient,
        deviceIdentity = deviceIdentity,
        trialDeviceBinding = trialDeviceBinding,
        secureStore = secureStore,
        profileDecryptor = profileDecryptor,
        tunnelProfilePreparer = TunnelProfilePreparer(
            xrayRuntime,
            includeTuic = TunnelEngineKind.LEVIK_TUIC in tunnelEngineRegistry.supportedProfileEngines,
            includeGame = TunnelEngineKind.LEVIK_GAME in tunnelEngineRegistry.supportedProfileEngines,
            includeTrustTunnel = TunnelEngineKind.LEVIK_TRUSTTUNNEL in tunnelEngineRegistry.supportedProfileEngines,
            includeExternalPool = !BuildConfig.IS_PLAY_DISTRIBUTION,
            includeTsubasa = TunnelEngineKind.LEVIK_TSUBASA in tunnelEngineRegistry.supportedProfileEngines &&
                tsubasaHost?.isEnabled() == true,
            tsubasaEndpointFilter = { endpoint ->
                tsubasaHost?.supportsEndpoint(endpoint.generation, endpoint.requiredCapabilities.toSet()) == true
            },
        ),
        supportedTunnelEngines = tunnelEngineRegistry.supportedProfileEngines,
        json = json,
        tsubasaHost = tsubasaHost,
    ).also { repo ->
        tsubasaHost?.setOnEndpointVerified { assignmentId, moduleSha256 ->
            nativeCleanupScope.launch {
                repo.commitVerifiedTsubasaConnection(assignmentId, moduleSha256)
            }
        }
    }

    val powerState = PowerStateMonitor(application)
    val trafficHistoryStore = TrafficHistoryStore(application, json, nativeCleanupScope)
    val vpnController = VpnController(application, secureStore)

    /** LevikDrop, files between the user's own devices (Direct builds), docs/levik-drop.md. */
    private val dropEngine = if (BuildConfig.IS_PLAY_DISTRIBUTION) {
        null
    } else {
        DropEngine(
            api = RepositoryDropApi(repository),
            secrets = SecureDropSecrets(secureStore),
            loadIdentity = KeystoreDropIdentity::load,
            stateFile = File(application.noBackupFilesDir, "levikdrop/state.json"),
            sources = ContentDropSources(application),
            folders = AndroidDropFolders(application),
            errorCode = RepositoryDropApi::errorCode,
            log = { line -> AppLogger.i("LevikDrop", line) },
            interactive = powerState.interactive,
        )
    }

    val appPlatform = com.leviknet.vpn.core.platform.AppPlatform(
        context = application,
        settings = settings,
        repository = repository,
        vpnController = vpnController,
        directNetwork = whitelistDetector::directNetwork,
        scope = nativeCleanupScope,
        json = json,
        updateManager = updateManager.takeIf { BuildConfig.SELF_UPDATE_ENABLED },
        diagnosticsNote = ::diagnosticsNote,
        drop = dropEngine,
        interactive = powerState.interactive,
        tsubasaHost = tsubasaHost,
    )

    /** A remote request authorizes a summary only. Logs require a local preview and explicit opt-in. */
    private suspend fun diagnosticsNote(): String {
        val report = NetworkDiagnostics.runDiagnostics(
            vpnSnapshot = vpnController.state.value,
            apiClient = apiClient,
            sendTelemetry = false,
            includeIp = false,
        )
        return SupportNoteClient().create(report.supportSummary())
    }

    private val wifiAutoConnectMonitor = WifiAutoConnectMonitor(
        context = application,
        settings = settings,
        vpnController = vpnController,
        scope = nativeCleanupScope,
    )

    init {
        nativeCleanupScope.launch {
            signedRoutingCatalog.load()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) appAdBlockCatalog.load()
            allowlistProbes.load()
            if (APP_CATALOG_ENABLED) appCatalog.load()
            while (true) {
                signedRoutingCatalog.refreshIfDue(CATALOG_REFRESH_INTERVAL)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && settings.appAdBlock.value.mode != AppAdBlockMode.OFF) {
                    appAdBlockCatalog.refreshIfDue(CATALOG_REFRESH_INTERVAL)
                }
                serviceEndpoints.refreshIfDue(ENDPOINTS_REFRESH_MS)
                if (APP_CATALOG_ENABLED) appCatalog.refreshIfDue(ENDPOINTS_REFRESH_MS)
                allowlistProbes.refreshIfDue()
                delay(CATALOG_REFRESH_INTERVAL.toMillis())
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) nativeCleanupScope.launch {
            settings.appAdBlock.map { it.mode != AppAdBlockMode.OFF }.distinctUntilChanged().collectLatest { enabled ->
                if (enabled) appAdBlockCatalog.refreshIfDue(CATALOG_REFRESH_INTERVAL)
            }
        }
        wifiAutoConnectMonitor.start()
        appPlatform.start()
        nativeCleanupScope.launch {
            settings.whitelistMapEnabled.collect { enabled ->
                WhitelistMapWorker.configure(application, enabled)
                if (!enabled) whitelistMapReporter.clear()
            }
        }
        nativeCleanupScope.launch {
            combine(
                settings.connectionTelemetryEnabled,
                settings.connectionTelemetryNoticeShown,
            ) { enabled, noticeShown ->
                // Debug builds are the developer's test runs, not users' connections.
                !BuildConfig.DEBUG && enabled && noticeShown
            }
                .collect(connectionTelemetry::setEnabled)
        }
        CensorshipRadarWorker.configure(
            application,
            settings.anonymousTelemetryEnabled.value,
        )
    }

    companion object {
        private val CATALOG_REFRESH_INTERVAL = Duration.ofHours(6)
        private const val ENDPOINTS_REFRESH_MS = 12 * 60 * 60 * 1000L

        /** The app catalog and the bank prompt are part of the Direct build only. */
        val APP_CATALOG_ENABLED = !BuildConfig.IS_PLAY_DISTRIBUTION
        private const val ENDPOINTS_RETRY_MS = 60 * 1000L
    }
}
