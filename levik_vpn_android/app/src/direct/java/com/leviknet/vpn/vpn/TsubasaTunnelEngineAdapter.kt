package com.leviknet.vpn.vpn

import com.leviknet.vpn.core.telemetry.TsubasaModule
import android.net.Network
import com.leviknet.vpn.core.logger.AppLogger
import com.leviknet.vpn.corehost.CoreFallbackReason
import com.leviknet.vpn.corehost.CoreHostClient
import com.leviknet.vpn.corehost.CoreHostException
import com.leviknet.vpn.corehost.CoreModuleId
import com.leviknet.vpn.corehost.CorePowerMode
import com.leviknet.vpn.corehost.CoreSessionHandle
import com.leviknet.vpn.corehost.CoreSessionMode
import com.leviknet.vpn.corehost.CoreSessionRequest
import com.leviknet.vpn.corehost.TsubasaCoreConfig
import java.net.Inet4Address
import java.net.InetAddress
import java.time.Clock
import java.time.Instant
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Direct-only Tsubasa engine adapter over [LoopbackSocksTunnelEngineAdapter] backed by the
 * isolated [CoreHostClient]. Xray retains TUN, DNS, split tunneling, adblock, and routing rules.
 */
internal class TsubasaTunnelEngineAdapter(
    private val coreHostClient: CoreHostClient?,
    xrayRuntime: XrayRuntime,
    private val clock: Clock = Clock.systemUTC(),
    private val hostResolver: suspend (host: String, network: Network?) -> String? = ::resolveHostOnPhysicalNetwork,
    private val wakeScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    validate: (String, LocalProxyEndpoint) -> Unit = { _, _ -> },
) : TunnelEngineAdapter, TsubasaHostBridge {

    private val onEndpointVerifiedRef = AtomicReference<(String, String) -> Unit>({ _, _ -> })
    private val sessionLock = Any()
    private val pendingByRequest = IdentityHashMap<TunnelEngineRequest, TsubasaCoreNativeSession>()
    private val sessionsByOwner = mutableMapOf<Long, Pair<PreparedTunnelEngineSession, TsubasaCoreNativeSession>>()

    private val delegate = LoopbackSocksTunnelEngineAdapter(
        kind = TunnelEngineKind.LEVIK_TSUBASA,
        protocol = "tsubasa",
        xrayRuntime = xrayRuntime,
        createSession = { request, environment ->
            require(request is TunnelEngineRequest.Tsubasa)
            val client = coreHostClient ?: throw TunnelEngineFailureException("tsubasa_core_unavailable")
            TsubasaCoreNativeSession(
                config = request.config,
                environment = environment,
                coreHostClient = client,
                clock = clock,
                hostResolver = hostResolver,
                wakeScope = wakeScope,
                onEndpointVerified = { assignmentId, moduleSha256 ->
                    onEndpointVerifiedRef.get().invoke(assignmentId, moduleSha256)
                },
            ).also { session ->
                synchronized(sessionLock) { pendingByRequest[request] = session }
            }
        },
        // Tsubasa does not spawn parallel background probe processes; manual / verified connect only.
        createProbe = { _, _ -> null },
        validate = validate,
    )

    override val kind: TunnelEngineKind = TunnelEngineKind.LEVIK_TSUBASA

    override fun claimOwner(owner: Long) = delegate.claimOwner(owner)

    override fun retireOwner(owner: Long) {
        synchronized(sessionLock) { sessionsByOwner.remove(owner) }
        delegate.retireOwner(owner)
    }

    override suspend fun prepareRouteProbe(server: TunnelServer, environment: TunnelEngineEnvironment): NativeRouteProbe? =
        delegate.prepareRouteProbe(server, environment)

    override suspend fun prepare(
        owner: Long,
        request: TunnelEngineRequest,
        environment: TunnelEngineEnvironment,
    ): PreparedTunnelEngineSession = try {
        val prepared = delegate.prepare(owner, request, environment)
        synchronized(sessionLock) {
            val session = pendingByRequest.remove(request)
            if (session != null) {
                sessionsByOwner[owner] = prepared to session
            }
        }
        prepared
    } catch (error: Throwable) {
        synchronized(sessionLock) { pendingByRequest.remove(request) }
        throw error
    }

    override suspend fun start(
        owner: Long,
        prepared: PreparedTunnelEngineSession,
        tun: TunnelFileDescriptorHandle,
    ): Long = delegate.start(owner, prepared, tun)

    override fun stop(owner: Long, prepared: PreparedTunnelEngineSession?, lease: Long?) {
        delegate.stop(owner, prepared, lease)
        synchronized(sessionLock) {
            val entry = sessionsByOwner[owner]
            if (entry != null && (prepared == null || entry.first === prepared)) {
                sessionsByOwner.remove(owner)
            }
        }
    }

    override fun onDeviceWake(owner: Long, prepared: PreparedTunnelEngineSession?) =
        delegate.onDeviceWake(owner, prepared)

    override suspend fun onNetworkChanged(owner: Long, prepared: PreparedTunnelEngineSession?): Boolean =
        delegate.onNetworkChanged(owner, prepared)

    override fun onPathVerified(owner: Long, prepared: PreparedTunnelEngineSession?) =
        delegate.onPathVerified(owner, prepared)

    override suspend fun tsubasaTelemetry(owner: Long, prepared: PreparedTunnelEngineSession?): TsubasaSessionTelemetry? =
        delegate.tsubasaTelemetry(owner, prepared)

    override fun onPowerStateChanged(
        owner: Long,
        prepared: PreparedTunnelEngineSession?,
        interactive: Boolean,
        deviceIdle: Boolean,
        powerSave: Boolean,
        primaryCellular: Boolean,
    ) {
        val session = synchronized(sessionLock) {
            val entry = sessionsByOwner[owner]
            if (entry != null && (prepared == null || entry.first === prepared)) entry.second else null
        } ?: return
        session.onPowerStateChanged(interactive, deviceIdle, powerSave, primaryCellular)
    }

    override fun retireIdleProcesses() {
        coreHostClient?.retireIdleSlots()
    }

    override fun hasActiveTurbo(): Boolean = synchronized(sessionLock) {
        sessionsByOwner.values.any { (_, session) -> session.hasActiveTurbo() }
    }

    // --- TsubasaHostBridge ---

    override fun isEnabled(): Boolean =
        coreHostClient?.isModuleSupported(CoreModuleId.TSUBASA) == true

    override fun hasRunnableModule(): Boolean =
        coreHostClient?.capabilities(CoreModuleId.TSUBASA)?.hasRunnableModule == true

    override fun workingGenerations(): Set<String> =
        coreHostClient?.capabilities(CoreModuleId.TSUBASA)?.workingGenerations.orEmpty()

    override fun fallbackGenerations(): Set<String> =
        coreHostClient?.capabilities(CoreModuleId.TSUBASA)?.fallbackGenerations.orEmpty()

    override fun advertisedGenerations(): List<String> =
        coreHostClient?.capabilities(CoreModuleId.TSUBASA)?.advertisedGenerations.orEmpty()

    override fun stagedCandidateGenerations(): Set<String> =
        coreHostClient?.capabilities(CoreModuleId.TSUBASA)?.stagedCandidateGenerations.orEmpty()

    override fun activeModuleSha256(): String? =
        coreHostClient?.capabilities(CoreModuleId.TSUBASA)?.activeModuleSha256

    override fun stagedCandidateSha256(): String? =
        coreHostClient?.capabilities(CoreModuleId.TSUBASA)?.stagedCandidateSha256

    override fun isModuleHashDenied(sha256: String): Boolean =
        coreHostClient?.isModuleHashDenied(CoreModuleId.TSUBASA, sha256) == true

    override fun supportsEndpoint(generation: String, requiredCapabilities: Set<String>): Boolean =
        coreHostClient?.supportsEndpoint(CoreModuleId.TSUBASA, generation, requiredCapabilities) == true

    override fun setOptionalCoreModules(tuic: Boolean, trustTunnel: Boolean) {
        coreHostClient?.setOptionalCoreModules(tuic, trustTunnel)
    }

    override fun setRemoteCoreUpdatesEnabled(enabled: Boolean) {
        coreHostClient?.setRemoteCoreUpdatesEnabled(enabled)
    }

    override fun notifyCatalogRevisionHint(moduleId: String, revision: Long?) {
        val parsed = CoreModuleId.fromWireId(moduleId) ?: return
        coreHostClient?.notifyCatalogRevisionHint(parsed, revision)
    }

    override fun setOnEndpointVerified(callback: (assignmentId: String, moduleSha256: String) -> Unit) {
        onEndpointVerifiedRef.set(callback)
    }
}

internal class TsubasaCoreNativeSession(
    private val config: TsubasaServerConfig,
    private val environment: TunnelEngineEnvironment,
    private val coreHostClient: CoreHostClient,
    private val clock: Clock = Clock.systemUTC(),
    private val hostResolver: suspend (host: String, network: Network?) -> String? = ::resolveHostOnPhysicalNetwork,
    private val wakeScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onEndpointVerified: (assignmentId: String, moduleSha256: String) -> Unit = { _, _ -> },
) : NativeSocksSession {
    private val stopped = AtomicBoolean(false)
    private val verifiedReported = AtomicBoolean(false)
    private val telemetryRun = Any()
    private val handleRef = AtomicReference<CoreSessionHandle?>(null)
    private val alternatePath by lazy { environment.tsubasaPath?.invoke(::onNetworkChanged) }
    private val powerLock = Any()
    private var desiredPowerFlags: Int? = null
    private var lastSentPowerFlags: Int? = null
    private var powerSyncRunning = false
    @Volatile private var activeEndpoint: TsubasaEndpoint? = null

    override suspend fun prepare(): LocalProxyEndpoint {
        val now = clock.instant()
        val validUntil = runCatching { Instant.parse(config.validUntil) }.getOrNull()
            ?: throw TunnelEngineFailureException("tsubasa_credential_expired")
        if (!validUntil.isAfter(now)) {
            throw TunnelEngineFailureException("tsubasa_credential_expired")
        }

        val ordered = selectOrderedEndpoints(now)
        if (ordered.isEmpty()) {
            throw TunnelEngineFailureException("tsubasa_no_compatible_endpoint")
        }

        val attemptId = "tsubasa-${UUID.randomUUID().toString().replace("-", "").take(16)}"
        var lastFailure: TunnelEngineFailureException? = null
        val attempted = mutableListOf<TsubasaEndpoint>()
        var nextEndpoint: TsubasaEndpoint? = ordered.first()

        // Try staged-generation primary (during overlap) or primary first; allow at most ONE fallback attempt.
        // On module/generation failure or quarantine, jump directly to a different supported generation
        // (e.g. staged gen3 -> working gen2 primary) so staged reserve endpoints never starve rollback.
        for (index in 0 until MAX_ENDPOINT_ATTEMPTS) {
            val endpoint = nextEndpoint ?: break
            nextEndpoint = null
            attempted += endpoint
            if (stopped.get()) throw CancellationException("Tsubasa session stopped during prepare")
            try {
                val resolvedIp = resolveLiteralIp(endpoint.host, environment.network)
                    ?: throw TunnelEngineFailureException("tsubasa_dns_failed")
                val sessionId = "${attemptId}-e$index"
                val coreConfig = TsubasaCoreConfig(
                    schema = 1,
                    sessionId = sessionId,
                    generation = endpoint.generation,
                    host = resolvedIp,
                    ports = endpoint.ports,
                    psk = endpoint.secret,
                    presetId = endpoint.presetId,
                    requiredCapabilities = endpoint.requiredCapabilities.ifEmpty {
                        TsubasaCoreConfig.DEFAULT_REQUIRED_CAPABILITIES
                    },
                    keepaliveMs = TsubasaCoreConfig.keepaliveMsForTransport(environment.tsubasaTransport),
                )
                val request = CoreSessionRequest(
                    moduleId = CoreModuleId.TSUBASA,
                    attemptId = attemptId,
                    configSchema = 1,
                    configJson = coreConfig.toValidatedJson(),
                    serverGeneration = endpoint.generation,
                    requiredCapabilities = coreConfig.requiredCapabilities.toSet(),
                    assignmentId = endpoint.assignmentId,
                    mode = CoreSessionMode.PRIMARY,
                    protectAndBind = { fd -> environment.protector.protectAndBind(fd) },
                    alternatePath = alternatePath,
                    primaryTransport = environment.tsubasaTransport,
                    onTerminalFailure = { rawCode ->
                        if (!stopped.get()) {
                            val normalized = normalizeTsubasaErrorCode(rawCode)
                            runCatching { AppLogger.w(LOG_TAG, "Tsubasa core host failed: $normalized") }
                            environment.terminalFailureHandler(normalized)
                        }
                    },
                )
                val handle = coreHostClient.startSession(request)
                // Publish first. A concurrent stop either owns this handle or leaves it for us
                // to retire; checking stopped before publication would leave a leak window.
                activeEndpoint = endpoint
                handleRef.set(handle)
                if (stopped.get()) {
                    if (handleRef.compareAndSet(handle, null)) runCatching { handle.stop(voluntary = true) }
                    throw CancellationException("Tsubasa session stopped after start")
                }
                return handle.proxyEndpoint
            } catch (error: CancellationException) {
                throw error
            } catch (error: CoreHostException) {
                val failure = TunnelEngineFailureException(normalizeTsubasaErrorCode(error.code))
                lastFailure = failure
                if (isTerminalCoreError(error.code)) throw failure
                nextEndpoint = selectFallbackEndpoint(ordered, endpoint, attempted, error.code)
                runCatching {
                    AppLogger.w(
                        LOG_TAG,
                        "Tsubasa endpoint attempt $index failed (${failure.code}); " +
                            if (nextEndpoint != null) "trying fallback" else "no fallback available",
                    )
                }
            } catch (error: TunnelEngineFailureException) {
                lastFailure = error
                if (isTerminalCoreError(error.code)) throw error
                nextEndpoint = selectFallbackEndpoint(ordered, endpoint, attempted, error.code)
            } catch (_: Throwable) {
                lastFailure = TunnelEngineFailureException("tsubasa_prepare_failed")
                nextEndpoint = selectFallbackEndpoint(ordered, endpoint, attempted, "prepare_failed")
            }
        }
        throw lastFailure ?: TunnelEngineFailureException("tsubasa_prepare_failed")
    }

    override fun onPathVerified() {
        val handle = handleRef.get() ?: return
        val endpoint = activeEndpoint ?: return
        if (stopped.get()) return
        if (verifiedReported.compareAndSet(false, true)) {
            runCatching { handle.reportPathVerified() }
            runCatching { onEndpointVerified(endpoint.assignmentId, handle.moduleSha256) }
        }
    }

    override suspend fun onNetworkChanged(): Boolean {
        val handle = handleRef.get() ?: return false
        if (stopped.get()) return false
        alternatePath?.onRebindStarting()
        return withTimeoutOrNull(NETWORK_EVENT_TIMEOUT_MS) {
            runCatching { handle.notifyNetworkChanged() }.getOrDefault(false)
        } == true
    }

    override fun onDeviceWake() {
        val handle = handleRef.get() ?: return
        if (stopped.get()) return
        wakeScope.launch {
            if (stopped.get() || handleRef.get() !== handle) return@launch
            withTimeoutOrNull(NETWORK_EVENT_TIMEOUT_MS) {
                runCatching { handle.notifyWake() }
            }
        }
    }

    fun hasActiveTurbo(): Boolean {
        if (stopped.get()) return false
        return handleRef.get()?.isTurboActive == true || alternatePath?.isTurboActive == true
    }

    fun onPowerStateChanged(
        interactive: Boolean,
        deviceIdle: Boolean,
        powerSave: Boolean,
        primaryCellular: Boolean,
    ) {
        val handle = handleRef.get() ?: return
        if (stopped.get()) return
        val flags = CorePowerMode.flags(
            interactive = interactive,
            deviceIdle = deviceIdle,
            powerSave = powerSave,
            primaryCellular = primaryCellular,
        )
        val shouldLaunch = synchronized(powerLock) {
            if (desiredPowerFlags == flags && (powerSyncRunning || lastSentPowerFlags == flags)) {
                return
            }
            desiredPowerFlags = flags
            if (powerSyncRunning) {
                false
            } else {
                powerSyncRunning = true
                true
            }
        }
        if (!shouldLaunch) return
        wakeScope.launch {
            while (true) {
                val target = synchronized(powerLock) {
                    val next = desiredPowerFlags
                    if (stopped.get() || handleRef.get() !== handle || next == null || next == lastSentPowerFlags) {
                        powerSyncRunning = false
                        return@launch
                    }
                    next
                }
                val ok = withTimeoutOrNull(NETWORK_EVENT_TIMEOUT_MS) {
                    runCatching { handle.setPowerMode(target) }.getOrDefault(false)
                } == true
                synchronized(powerLock) {
                    if (ok) {
                        lastSentPowerFlags = target
                    } else if (desiredPowerFlags == target) {
                        powerSyncRunning = false
                        return@launch
                    }
                }
            }
        }
    }

    override suspend fun telemetrySnapshot(): TsubasaSessionTelemetry? {
        val handle = handleRef.get() ?: return null
        val endpoint = activeEndpoint ?: return null
        val stats = withTimeoutOrNull(STATS_TIMEOUT_MS) {
            runCatching { handle.stats() }.getOrNull()
        }
        if (stopped.get() || handleRef.get() !== handle) return null
        val fallbackCode = handle.fallbackReason.code.takeUnless { it == CoreFallbackReason.NONE.code }
        return TsubasaSessionTelemetry(
            moduleVer = handle.moduleVersion,
            runMarker = telemetryRun,
            module = handle.runtimeBuild?.let {
                TsubasaModule(it, handle.moduleSource, handle.moduleRevision, handle.isCandidateTrial)
            },
            update = handle.update,
            turbo = stats?.turbo?.copy(secondaryInterface = alternatePath?.boundToCellular == true),
            abi = handle.abi,
            hostApi = handle.hostApiVersion,
            generation = endpoint.generation,
            presetId = endpoint.presetId,
            usedFallback = handle.usedFallback,
            candidateTrial = handle.isCandidateTrial,
            fallbackCode = fallbackCode,
            fecOverheadPct = stats?.fecOverheadPct,
            lossPct = stats?.lossPct,
            rttMs = stats?.rttMs,
        )
    }

    override fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        alternatePath?.close()
        val handle = handleRef.getAndSet(null) ?: return
        runCatching { handle.stop(voluntary = true) }
    }

    override fun stopWithFailure(failureCode: String) {
        if (!stopped.compareAndSet(false, true)) return
        alternatePath?.close()
        val handle = handleRef.getAndSet(null) ?: return
        runCatching { handle.stop(voluntary = false, failureCode = normalizeCoreFailureCode(failureCode)) }
    }

    private fun selectOrderedEndpoints(now: Instant): List<TsubasaEndpoint> {
        val capabilities = coreHostClient.capabilities(CoreModuleId.TSUBASA)
        val stagedGens = capabilities.stagedCandidateGenerations
        val workingGens = capabilities.workingGenerations
        val valid = config.endpoints.filter { endpoint ->
            val expiry = runCatching { Instant.parse(endpoint.expiresAt) }.getOrNull() ?: return@filter false
            expiry.isAfter(now) &&
                endpoint.presetId in TSUBASA_SUPPORTED_PRESETS &&
                coreHostClient.supportsEndpoint(
                    CoreModuleId.TSUBASA,
                    endpoint.generation,
                    endpoint.requiredCapabilities.toSet(),
                )
        }
        // Prefer primary before reserve; during generation overlap, put staged candidate generation
        // first so the trial module exercises its matching endpoint while keeping working generation
        // as the immediate second candidate if fallback occurs.
        return valid.sortedWith(
            compareBy<TsubasaEndpoint>(
                {
                    when {
                        stagedGens.isNotEmpty() && it.generation in stagedGens -> 0
                        it.generation in workingGens -> 1
                        else -> 2
                    }
                },
                { if (it.role == TsubasaEndpointRole.PRIMARY) 0 else 1 },
            ),
        )
    }

    private fun selectFallbackEndpoint(
        ordered: List<TsubasaEndpoint>,
        failed: TsubasaEndpoint,
        attempted: List<TsubasaEndpoint>,
        rawErrorCode: String,
    ): TsubasaEndpoint? {
        val remaining = ordered.filter { candidate ->
            candidate !in attempted &&
                coreHostClient.supportsEndpoint(
                    CoreModuleId.TSUBASA,
                    candidate.generation,
                    candidate.requiredCapabilities.toSet(),
                )
        }
        if (remaining.isEmpty()) return null
        val preferDifferentGeneration = isModuleOrGenerationFailure(rawErrorCode) ||
            !coreHostClient.supportsEndpoint(
                CoreModuleId.TSUBASA,
                failed.generation,
                failed.requiredCapabilities.toSet(),
            )
        if (preferDifferentGeneration) {
            remaining.firstOrNull { it.generation != failed.generation }?.let { return it }
        }
        return remaining.firstOrNull()
    }

    private suspend fun resolveLiteralIp(host: String, network: Network?): String? {
        val normalized = host.trim().removeSurrounding("[", "]")
        if (TsubasaCoreConfig.isNumericIpLiteral(normalized)) return normalized
        return hostResolver(normalized, network)?.takeIf(TsubasaCoreConfig::isNumericIpLiteral)
    }

    private companion object {
        const val LOG_TAG = "TsubasaTunnel"
        const val MAX_ENDPOINT_ATTEMPTS = 2
        const val NETWORK_EVENT_TIMEOUT_MS = 5_000L
        const val STATS_TIMEOUT_MS = 1_000L
    }
}

internal suspend fun resolveHostOnPhysicalNetwork(host: String, network: Network?): String? =
    withContext(Dispatchers.IO) {
        if (network == null) return@withContext null
        val addresses = runCatching { network.getAllByName(host) }.getOrNull()?.toList().orEmpty()
        val chosen = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull()
        chosen?.hostAddress?.substringBefore('%')
    }

internal fun normalizeTsubasaErrorCode(raw: String): String {
    val clean = raw.trim().lowercase().replace(Regex("[^a-z0-9_]"), "_").take(80)
    if (clean.isEmpty()) return "tsubasa_prepare_failed"
    return if (clean.startsWith("tsubasa_")) clean else "tsubasa_$clean"
}

internal fun normalizeCoreFailureCode(raw: String): String {
    val clean = raw.trim().lowercase().replace(Regex("[^a-z0-9_]"), "_").removePrefix("tsubasa_").take(80)
    return clean.ifEmpty { "prepare_failed" }
}

private fun isTerminalCoreError(code: String): Boolean = code in setOf(
    "module_denied",
    "denied_by_policy",
    "unsupported_abi",
    "incompatible_with_apk",
    "module_disabled",
    "tsubasa_module_denied",
    "tsubasa_denied_by_policy",
    "tsubasa_unsupported_abi",
    "tsubasa_core_unavailable",
    "tsubasa_credential_expired",
    "tsubasa_revoked",
)

private fun isModuleOrGenerationFailure(code: String): Boolean =
    normalizeCoreFailureCode(code) in setOf(
        "module_unavailable",
        "load_failed",
        "core_dlopen_failed",
        "core_symbol_missing",
        "core_abi_mismatch",
        "core_tamper_detected",
        "core_permission_error",
        "self_test_failed",
        "core_self_test_failed",
        "core_process_died",
        "core_process_crashed",
        "core_start_crashed",
        "capability_missing",
        "internal_error",
    )
