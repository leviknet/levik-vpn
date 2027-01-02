package com.leviknet.vpn.corehost

import android.content.Context
import android.os.Build
import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.LevikVpnApplication
import java.io.File

/**
 * Direct-only main-process singleton entrypoint for [CoreHostClient].
 * Never instantiable from isolated `:core_*` or `:yandex_guest` processes.
 */
object CoreHostRuntime {
    @Volatile
    private var instance: CoreHostController? = null

    fun get(context: Context): CoreHostClient = getController(context)

    internal fun getController(context: Context): CoreHostController {
        val appContext = context.applicationContext
        check(LevikVpnApplication.isMainProcess(appContext)) {
            "CoreHostRuntime must only be accessed from the main application process"
        }
        instance?.let { return it }
        return synchronized(this) {
            instance ?: buildController(appContext).also { instance = it }
        }
    }

    private fun buildController(appContext: Context): CoreHostController {
        // A periodic job may cold-start the process before AppPlatform restores
        // remote configuration. Reuse the last applied policy during that window.
        val policy = appContext.getSharedPreferences("core_channel_policy", Context.MODE_PRIVATE)
        val featureConfig = CoreHostFeatureConfig(
            tsubasaHostEnabled = BuildConfig.CORE_HOST_TSUBASA_ENABLED,
            tuicDynamicHostEnabled = policy.getBoolean("tuic", BuildConfig.CORE_HOST_TUIC_ENABLED),
            trustTunnelDynamicHostEnabled = policy.getBoolean("trusttunnel", BuildConfig.CORE_HOST_TRUSTTUNNEL_ENABLED),
            remoteCoreUpdatesEnabled = policy.getBoolean("background", BuildConfig.CORE_MODULE_AUTO_UPDATE_ENABLED),
        )
        val rootDir = File(appContext.noBackupFilesDir, "corehost")
        val store = CoreStore(rootDir)
        val preferences = AndroidCoreUpdatePreferences(appContext)
        val slotPool = CoreProcessSlotPool(
            connector = AndroidCoreHostSlotConnector(appContext),
            memoryPolicy = AndroidCoreMemoryPolicy(appContext, featureConfig.lowRamMemoryClassThresholdMb),
        )
        val nativeLibDir = appContext.applicationInfo.nativeLibraryDir
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
        val currentAbi = CoreProcessAbiDetector.currentProcessAbi() ?: "arm64-v8a"
        val currentApi = Build.VERSION.SDK_INT
        val apkVersionCode = BuildConfig.VERSION_CODE
        val apkLastUpdateTime = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        val builtInDigestCache = appContext.getSharedPreferences("core_builtin_digest_cache", Context.MODE_PRIVATE)

        val builtInCache = mutableMapOf<CoreModuleId, StoredModuleEntry?>()
        val journals = linkedMapOf<CoreModuleId, CoreLaunchJournal>()
        val selectors = linkedMapOf<CoreModuleId, CoreVersionSelector>()
        val updateEngines = linkedMapOf<CoreModuleId, CoreUpdateEngine>()

        val configuredKeyRing = buildConfiguredKeyRingOrNull(appContext)
        val downloader = CoreMirrorDownloader()

        CoreModuleId.entries.forEach { moduleId ->
            val adapter = featureConfig.adapterFor(moduleId)
            val journal = CoreLaunchJournal(
                journalFile = File(File(rootDir, "journal"), "${moduleId.wireId}.json"),
                moduleId = moduleId,
            )
            val builtInProvider: () -> StoredModuleEntry? = {
                synchronized(builtInCache) {
                    if (moduleId in builtInCache) {
                        builtInCache[moduleId]
                    } else {
                        discoverBuiltInModule(
                            nativeLibDir = nativeLibDir,
                            adapter = adapter,
                            abi = currentAbi,
                            apkVersionCode = apkVersionCode,
                            apkLastUpdateTime = apkLastUpdateTime,
                            digestCache = builtInDigestCache,
                        ).also { builtInCache[moduleId] = it }
                    }
                }
            }
            val selector = CoreVersionSelector(
                moduleId = moduleId,
                journal = journal,
                builtInProvider = builtInProvider,
                apkVersionCode = apkVersionCode,
                apiLevel = currentApi,
                abi = currentAbi,
            )
            journals[moduleId] = journal
            selectors[moduleId] = selector

            if (configuredKeyRing != null) {
                val verifier = CoreManifestVerifier(
                    keyRing = configuredKeyRing,
                    expectedPackageId = appContext.packageName,
                    expectedModuleId = moduleId,
                    expectedChannel = featureConfig.channel,
                    currentApkVersionCode = apkVersionCode,
                    currentApiLevel = currentApi,
                    currentAbi = currentAbi,
                    rolloutBucket = preferences.rolloutBucket,
                )
                updateEngines[moduleId] = CoreUpdateEngine(
                    moduleId = moduleId,
                    channel = featureConfig.channel,
                    verifier = verifier,
                    keyRing = configuredKeyRing,
                    transport = downloader,
                    store = store,
                    journal = journal,
                    selector = selector,
                    slotPool = slotPool,
                    preferences = preferences,
                    defaultRootSignerKeyId = PRIMARY_ROOT_KEY_ID,
                )
            }
        }

        return CoreHostController(
            featureConfig = featureConfig,
            store = store,
            slotPool = slotPool,
            preferences = preferences,
            journals = journals,
            selectors = selectors,
            updateEngines = updateEngines,
            builtInNativeLibraryDir = nativeLibDir,
            apkVersionCode = apkVersionCode,
            apiLevel = currentApi,
            abi = currentAbi,
            onUpdate = { observation ->
                val suppressStandalone = observation.status == "checking" ||
                    observation.status == "queued" ||
                    (observation.status == "deferred" && observation.reason == "network_policy") ||
                    (observation.status == "current" &&
                        observation.catalogRevision != null &&
                        observation.catalogRevision == preferences.lastReportedCurrentRevision)
                if (!suppressStandalone) {
                    if (observation.status == "current" && observation.catalogRevision != null) {
                        preferences.lastReportedCurrentRevision = observation.catalogRevision
                    }
                    (appContext as? LevikVpnApplication)?.initializedContainer?.connectionTelemetry
                        ?.reportCoreUpdate(currentAbi, observation)
                }
            },
            onPolicyChange = { background, tuic, trustTunnel ->
                policy.edit().putBoolean("background", background)
                    .putBoolean("tuic", tuic).putBoolean("trusttunnel", trustTunnel).apply()
            },
            onWorkScheduleChange = { enabled ->
                if (enabled && updateEngines.isNotEmpty()) {
                    val hasScheduledPref = policy.contains("scheduled_unmetered")
                    val prevUnmetered = policy.getBoolean("scheduled_unmetered", preferences.unmeteredOnly)
                    val replaceExisting = hasScheduledPref && prevUnmetered != preferences.unmeteredOnly
                    if (!hasScheduledPref || replaceExisting) {
                        policy.edit().putBoolean("scheduled_unmetered", preferences.unmeteredOnly).apply()
                    }
                    CoreUpdateWorker.enqueuePeriodic(
                        appContext,
                        preferences.rolloutBucket,
                        preferences.unmeteredOnly,
                        replaceExisting = replaceExisting,
                    )
                } else {
                    CoreUpdateWorker.cancelAll(appContext)
                }
            },
            onHintSchedule = { _, revision ->
                if (updateEngines.isNotEmpty()) {
                    CoreUpdateWorker.enqueueRateLimitedHintCheck(appContext, preferences, policyChanged = revision == 0L)
                }
            },
        )
    }

    private fun buildConfiguredKeyRingOrNull(context: Context): CoreTrustedKeyRing? {
        val primaryKey = BuildConfig.CORE_MODULE_ROOT_PUBLIC_KEY.trim()
        if (primaryKey.isEmpty()) return null
        val backupKey = BuildConfig.CORE_MODULE_BACKUP_ROOT_PUBLIC_KEY.trim()
        val state = context.getSharedPreferences("core_key_ring", Context.MODE_PRIVATE)
        return runCatching {
            CoreTrustedKeyRing(
                initialKeyRingVersion = state.getLong("version", 0),
                initialDigest = state.getString("digest", null),
                initialRevokedKeyIds = state.getStringSet("revoked", emptySet()).orEmpty(),
                persistVersion = { version, digest, revoked ->
                    check(state.edit().putLong("version", version).putString("digest", digest)
                        .putStringSet("revoked", revoked).commit())
                },
                primaryRoot = CoreRootKey(
                    keyId = PRIMARY_ROOT_KEY_ID,
                    algorithm = CoreKeyAlgorithm.ECDSA_P256,
                    publicKeyBase64 = primaryKey,
                    isBackupRoot = false,
                ),
                backupRoot = backupKey.takeIf { it.isNotEmpty() }?.let {
                    CoreRootKey(
                        keyId = BACKUP_ROOT_KEY_ID,
                        algorithm = CoreKeyAlgorithm.ECDSA_P256,
                        publicKeyBase64 = it,
                        isBackupRoot = true,
                    )
                },
            )
        }.getOrNull()
    }

    private fun discoverBuiltInModule(
        nativeLibDir: File?,
        adapter: CoreModuleAdapterDescriptor,
        abi: String,
        apkVersionCode: Int,
        apkLastUpdateTime: Long,
        digestCache: android.content.SharedPreferences,
    ): StoredModuleEntry? {
        if (nativeLibDir == null || abi !in CoreHostValidation.SUPPORTED_ABIS) return null
        val file = File(nativeLibDir, adapter.builtInLibraryName)
        if (!file.isFile) return null
        val size = file.length()
        val fingerprint = "$apkVersionCode|$apkLastUpdateTime|$abi|$size|${file.lastModified()}"
        val keyPrefix = adapter.moduleId.wireId
        val cachedFingerprint = digestCache.getString("${keyPrefix}_fp", null)
        val cachedSha = digestCache.getString("${keyPrefix}_sha", null)
        val sha = if (cachedFingerprint == fingerprint &&
            cachedSha != null &&
            CoreHostValidation.SHA256_REGEX.matches(cachedSha)
        ) {
            cachedSha
        } else {
            if (runCatching { CoreElfValidator.validate(file, abi) }.isFailure) return null
            val computed = runCatching { CoreStore.computeFileSha256(file) }.getOrNull() ?: return null
            digestCache.edit()
                .putString("${keyPrefix}_fp", fingerprint)
                .putString("${keyPrefix}_sha", computed)
                .apply()
            computed
        }
        return StoredModuleEntry(
            moduleId = adapter.moduleId.wireId,
            abi = abi,
            sha256 = sha,
            size = size,
            libraryFileName = file.name,
            levikBuild = "built-in-${BuildConfig.VERSION_CODE}",
            upstreamVersion = "built-in",
            hostApi = adapter.hostApiVersion,
            configSchemas = adapter.supportedConfigSchemas.toList(),
            serverGenerations = adapter.defaultBuiltInGenerations.toList(),
            requiredCapabilities = adapter.defaultBuiltInCapabilities.toList(),
            compatibleApkMinCode = apkVersionCode,
            compatibleApkMaxCode = apkVersionCode,
            minApi = CoreManifestVerifier.MIN_SUPPORTED_API,
            releaseNumber = 0L,
            isBuiltIn = true,
        )
    }

    private const val PRIMARY_ROOT_KEY_ID = "levik-core-root-v1"
    private const val BACKUP_ROOT_KEY_ID = "levik-core-root-backup-v1"
}
