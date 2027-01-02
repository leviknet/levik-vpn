package com.leviknet.vpn.corehost

import com.leviknet.vpn.vpn.TsubasaSecondaryPath
import com.leviknet.vpn.vpn.TsubasaTransport
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.leviknet.vpn.vpn.LocalProxyEndpoint
import java.io.FileDescriptor
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class CoreProcessSlotId(
    val serviceClassName: String,
    val processSuffix: String,
) {
    TSUBASA_PRIMARY(TsubasaCoreHostService::class.java.name, ":core_tsubasa"),
    TSUBASA_STANDBY(TsubasaStandbyCoreHostService::class.java.name, ":core_tsubasa_standby"),
    PROBE(CoreProbeHostService::class.java.name, ":core_probe"),
    TUIC_PRIMARY(TuicCoreHostService::class.java.name, ":core_tuic"),
    TRUSTTUNNEL_PRIMARY(TrustTunnelCoreHostService::class.java.name, ":core_trusttunnel"),
}

data class HostStartOutcome(
    val proxyEndpoint: LocalProxyEndpoint,
    val moduleBuild: String,
    val upstreamVersion: String,
)

data class HostProbeOutcome(
    val describe: NativeDescribeInfo,
    val selfTest: NativeSelfTestOutput,
)

/**
 * Abstract isolated-process RPC connection for a single pre-declared slot.
 * Implemented by [BoundCoreHostSlotConnection] on Android and by in-memory fakes in JVM tests.
 */
interface CoreHostSlotConnection {
    val slotId: CoreProcessSlotId
    val hostPid: Int
    val loadedModuleSha256: String?
    val isAlive: Boolean
    val isTurboActive: Boolean get() = false

    suspend fun describeAndSelfTest(
        moduleId: CoreModuleId,
        libraryPath: String,
        expectedSha256: String,
        hostApiVersion: Int,
    ): HostProbeOutcome

    suspend fun startSession(
        sessionId: String,
        moduleId: CoreModuleId,
        libraryPath: String,
        expectedSha256: String,
        hostApiVersion: Int,
        configSchema: Int,
        configJson: String,
        protectAndBind: (FileDescriptor) -> Boolean,
        primaryTransport: TsubasaTransport,
        alternatePath: TsubasaSecondaryPath?,
        onTerminalFailure: (String) -> Unit,
    ): HostStartOutcome

    suspend fun getStats(sessionId: String): NativeStatsOutput?

    suspend fun notifyNetworkChanged(sessionId: String): Boolean

    suspend fun notifyWake(sessionId: String): Boolean

    suspend fun setPowerMode(sessionId: String, modeFlags: Int): Boolean = true

    suspend fun stopSession(sessionId: String): Boolean

    /** Stops transport, exits isolated process, unbinds, and waits for process death confirmation. */
    suspend fun shutdownAndAwaitExit(timeoutMs: Long = 3_000L): Boolean

    fun unbind()
}

interface CoreHostSlotConnector {
    suspend fun bindSlot(slotId: CoreProcessSlotId, timeoutMs: Long = 5_000L): CoreHostSlotConnection
}

/**
 * Memory-class policy check (Plan Section 3.1.1): defers candidate probe on low-RAM devices
 * while a primary VPN session is active.
 */
fun interface CoreMemoryPolicy {
    fun isLowRamDevice(): Boolean
}

internal class AndroidCoreMemoryPolicy(
    private val context: Context,
    private val thresholdMb: Int = CoreHostFeatureConfig.DEFAULT_LOW_RAM_THRESHOLD_MB,
) : CoreMemoryPolicy {
    override fun isLowRamDevice(): Boolean = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        am.isLowRamDevice || am.memoryClass < thresholdMb
    }.getOrDefault(false)
}

/**
 * Coordinates pre-declared isolated process slots so a Go runtime is NEVER unloaded in-place
 * (Plan Section 3.1.4).
 *
 * When switching from library A to library B:
 * - If a free standby slot exists (e.g. `:core_tsubasa_standby`), acquires it immediately while
 *   shutting down the old slot cleanly.
 * - Otherwise calls `shutdownAndAwaitExit()` on the slot holding A and waits for process exit
 *   before binding a clean process for B.
 */
class CoreProcessSlotPool(
    private val connector: CoreHostSlotConnector,
    private val memoryPolicy: CoreMemoryPolicy,
) {
    private val lock = Any()
    private val liveSlots = ConcurrentHashMap<CoreProcessSlotId, SlotState>()
    private val pendingSlots = mutableSetOf<CoreProcessSlotId>()

    private data class SlotState(
        val connection: CoreHostSlotConnection,
        var loadedSha256: String? = null,
        var inUseBySessionId: String? = null,
    )

    fun hasActivePrimarySession(): Boolean = synchronized(lock) {
        liveSlots.values.any { it.connection.slotId != CoreProcessSlotId.PROBE && it.inUseBySessionId != null }
    }

    fun shouldDeferProbe(): Boolean = memoryPolicy.isLowRamDevice() && hasActivePrimarySession()

    fun primarySlotsFor(moduleId: CoreModuleId): List<CoreProcessSlotId> = when (moduleId) {
        CoreModuleId.TSUBASA -> listOf(CoreProcessSlotId.TSUBASA_PRIMARY, CoreProcessSlotId.TSUBASA_STANDBY)
        CoreModuleId.TUIC -> listOf(CoreProcessSlotId.TUIC_PRIMARY)
        CoreModuleId.TRUSTTUNNEL -> listOf(CoreProcessSlotId.TRUSTTUNNEL_PRIMARY)
    }

    suspend fun acquireSlotForSession(
        moduleId: CoreModuleId,
        mode: CoreSessionMode,
        targetSha256: String,
        sessionId: String,
    ): CoreHostSlotConnection {
        val candidates = if (mode == CoreSessionMode.PROBE) {
            listOf(CoreProcessSlotId.PROBE)
        } else {
            primarySlotsFor(moduleId)
        }

        // 1. Prefer an idle live slot that already loaded targetSha256 or hasn't loaded any library yet.
        val reusable = synchronized(lock) {
            candidates.firstNotNullOfOrNull { slotId ->
                val state = liveSlots[slotId]
                if (state != null &&
                    state.inUseBySessionId == null &&
                    state.connection.isAlive &&
                    (state.loadedSha256 == null || state.loadedSha256 == targetSha256)
                ) {
                    state.inUseBySessionId = sessionId
                    state
                } else {
                    null
                }
            }
        }
        if (reusable != null) {
            return reusable.connection
        }

        // 2. Pick a completely unbound, non-pending slot if available (e.g., standby slot when swapping A -> B!).
        val unboundSlotId = synchronized(lock) {
            candidates.firstOrNull { slotId -> liveSlots[slotId] == null && slotId !in pendingSlots }
                ?.also { pendingSlots += it }
        }
        if (unboundSlotId != null) {
            try {
                val conn = connector.bindSlot(unboundSlotId)
                val existingRemoteSha = conn.loadedModuleSha256?.takeIf { it.isNotEmpty() }
                if (existingRemoteSha != null && existingRemoteSha != targetSha256) {
                    conn.shutdownAndAwaitExit()
                    val freshConn = connector.bindSlot(unboundSlotId)
                    val stillLoaded = freshConn.loadedModuleSha256?.takeIf { it.isNotEmpty() }
                    if (stillLoaded != null && stillLoaded != targetSha256) {
                        freshConn.unbind()
                        throw CoreHostException(
                            "core_process_reload_required",
                            "Recycled slot still hosts an older module process",
                        )
                    }
                    registerAndMarkBusy(unboundSlotId, freshConn, stillLoaded, sessionId)
                    return freshConn
                }
                registerAndMarkBusy(unboundSlotId, conn, existingRemoteSha, sessionId)
                return conn
            } finally {
                synchronized(lock) { pendingSlots -= unboundSlotId }
            }
        }

        // 3. No free fresh slot: find an idle slot holding a DIFFERENT .so, terminate its process
        // and WAIT for exit before binding a fresh OS process (NEVER unload Go runtime in-place!).
        val staleToRecycle = synchronized(lock) {
            candidates.firstNotNullOfOrNull { slotId ->
                val state = liveSlots[slotId]
                if (state != null && state.inUseBySessionId == null && slotId !in pendingSlots) {
                    liveSlots.remove(slotId)
                    pendingSlots += slotId
                    state
                } else {
                    null
                }
            }
        } ?: throw CoreHostException("busy", "All isolated process slots for ${moduleId.wireId} are busy")

        try {
            staleToRecycle.connection.shutdownAndAwaitExit()
            val freshConn = connector.bindSlot(staleToRecycle.connection.slotId)
            val stillLoaded = freshConn.loadedModuleSha256?.takeIf { it.isNotEmpty() }
            if (stillLoaded != null && stillLoaded != targetSha256) {
                freshConn.unbind()
                throw CoreHostException(
                    "core_process_reload_required",
                    "Recycled slot did not exit previous module process",
                )
            }
            registerAndMarkBusy(freshConn.slotId, freshConn, stillLoaded, sessionId)
            return freshConn
        } finally {
            synchronized(lock) { pendingSlots -= staleToRecycle.connection.slotId }
        }
    }

    fun releaseSlot(
        slotId: CoreProcessSlotId,
        sessionId: String,
        loadedSha256: String?,
        keepWarm: Boolean = true,
    ): CoreHostSlotConnection? = synchronized(lock) {
        val state = liveSlots[slotId] ?: return null
        if (state.inUseBySessionId == sessionId) {
            state.inUseBySessionId = null
        }
        if (loadedSha256 != null) {
            state.loadedSha256 = loadedSha256
        }
        if (!keepWarm || !state.connection.isAlive) {
            liveSlots.remove(slotId)
            state.connection
        } else {
            null
        }
    }

    /** Retires any idle slot that holds an outdated module SHA-256 (called cleanly after A -> B swap). */
    suspend fun retireIdleSlotsNotMatching(moduleId: CoreModuleId, activeSha256: String) {
        val toShutdown = synchronized(lock) {
            primarySlotsFor(moduleId).mapNotNull { slotId ->
                val state = liveSlots[slotId]
                if (state != null &&
                    state.inUseBySessionId == null &&
                    slotId !in pendingSlots &&
                    state.loadedSha256 != null &&
                    state.loadedSha256 != activeSha256
                ) {
                    liveSlots.remove(slotId)
                    pendingSlots += slotId
                    slotId to state.connection
                } else {
                    null
                }
            }
        }
        toShutdown.forEach { (slotId, conn) ->
            try {
                runCatching { conn.shutdownAndAwaitExit() }
            } finally {
                synchronized(lock) { pendingSlots -= slotId }
            }
        }
    }

    /**
     * Retires any idle slot for [moduleId] other than [keepSlotId] so duplicate warm Go processes
     * (e.g. both `:core_tsubasa` and `:core_tsubasa_standby` holding the same SHA-256) never stay
     * resident simultaneously.
     */
    suspend fun retireIdleSlotsExcept(moduleId: CoreModuleId, keepSlotId: CoreProcessSlotId?) {
        val toShutdown = synchronized(lock) {
            primarySlotsFor(moduleId).mapNotNull { slotId ->
                if (slotId == keepSlotId || slotId in pendingSlots) return@mapNotNull null
                val state = liveSlots[slotId]
                if (state != null && state.inUseBySessionId == null) {
                    liveSlots.remove(slotId)
                    pendingSlots += slotId
                    slotId to state.connection
                } else {
                    null
                }
            }
        }
        toShutdown.forEach { (slotId, conn) ->
            try {
                runCatching { conn.shutdownAndAwaitExit() }
            } finally {
                synchronized(lock) { pendingSlots -= slotId }
            }
        }
    }

    /** Shuts down [slotId] if it is still idle (never interrupts an active or pending slot). */
    suspend fun retireSlotIfIdle(slotId: CoreProcessSlotId): Boolean {
        val conn = synchronized(lock) {
            val state = liveSlots[slotId]
            if (state != null && state.inUseBySessionId == null && slotId !in pendingSlots) {
                liveSlots.remove(slotId)
                pendingSlots += slotId
                state.connection
            } else {
                null
            }
        } ?: return false
        try {
            runCatching { conn.shutdownAndAwaitExit() }
        } finally {
            synchronized(lock) { pendingSlots -= slotId }
        }
        return true
    }

    /** Shuts down all currently idle slots across all modules (disconnect, pause, engine switch). */
    suspend fun retireAllIdleSlots() {
        val toShutdown = synchronized(lock) {
            liveSlots.keys.toList().mapNotNull { slotId ->
                val state = liveSlots[slotId]
                if (state != null && state.inUseBySessionId == null && slotId !in pendingSlots) {
                    liveSlots.remove(slotId)
                    pendingSlots += slotId
                    slotId to state.connection
                } else {
                    null
                }
            }
        }
        toShutdown.forEach { (slotId, conn) ->
            try {
                runCatching { conn.shutdownAndAwaitExit() }
            } finally {
                synchronized(lock) { pendingSlots -= slotId }
            }
        }
    }

    private fun registerAndMarkBusy(
        slotId: CoreProcessSlotId,
        conn: CoreHostSlotConnection,
        sha256: String?,
        sessionId: String,
    ) {
        synchronized(lock) {
            liveSlots[slotId] = SlotState(
                connection = conn,
                loadedSha256 = sha256,
                inUseBySessionId = sessionId,
            )
        }
    }

    internal fun markSlotLoaded(slotId: CoreProcessSlotId, sha256: String) {
        synchronized(lock) {
            liveSlots[slotId]?.loadedSha256 = sha256
        }
    }
}

/**
 * Android Binder implementation of [CoreHostSlotConnector] binding closed `CoreHostService` slots.
 */
internal class AndroidCoreHostSlotConnector(
    private val context: Context,
) : CoreHostSlotConnector {
    private val appContext = context.applicationContext

    override suspend fun bindSlot(slotId: CoreProcessSlotId, timeoutMs: Long): CoreHostSlotConnection {
        val component = ComponentName(appContext, slotId.serviceClassName)
        val intent = Intent(CoreHostService.ACTION_CORE_HOST).setComponent(component)

        val result = withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine { cont ->
                    val bound = AtomicBoolean(false)
                    val exited = CompletableDeferred<Unit>()
                    val alive = AtomicBoolean(true)
                    var serviceProxy: ICoreHostService? = null
                    lateinit var connection: ServiceConnection

                    val deathRecipient = IBinder.DeathRecipient {
                        alive.set(false)
                        exited.complete(Unit)
                    }

                    connection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                            if (name != component) {
                                runCatching { appContext.unbindService(this) }
                                if (cont.isActive) cont.resume(null)
                                return
                            }
                            runCatching { binder.linkToDeath(deathRecipient, 0) }
                            val proxy = ICoreHostService.Stub.asInterface(binder)
                            serviceProxy = proxy
                            if (cont.isActive) {
                                cont.resume(
                                    BoundCoreHostSlotConnection(
                                        appContext = appContext,
                                        slotId = slotId,
                                        proxy = proxy,
                                        serviceConnection = this,
                                        deathRecipient = deathRecipient,
                                        aliveFlag = alive,
                                        exitedDeferred = exited,
                                    ),
                                )
                            }
                        }

                        override fun onServiceDisconnected(name: ComponentName) {
                            alive.set(false)
                            exited.complete(Unit)
                        }

                        override fun onBindingDied(name: ComponentName) {
                            alive.set(false)
                            exited.complete(Unit)
                            if (cont.isActive) cont.resume(null)
                        }

                        override fun onNullBinding(name: ComponentName) {
                            alive.set(false)
                            exited.complete(Unit)
                            if (cont.isActive) cont.resume(null)
                        }
                    }

                    cont.invokeOnCancellation {
                        if (bound.compareAndSet(true, false) && serviceProxy == null) {
                            runCatching { appContext.unbindService(connection) }
                        }
                    }

                    val ok = runCatching {
                        appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                    }.getOrDefault(false)
                    bound.set(ok)
                    if (!ok && cont.isActive) {
                        cont.resume(null)
                    }
                }
            }
        }
        return result ?: throw CoreHostException("core_bind_timeout", "Timed out binding ${slotId.processSuffix}")
    }
}

internal class BoundCoreHostSlotConnection(
    private val appContext: Context,
    override val slotId: CoreProcessSlotId,
    private val proxy: ICoreHostService,
    private val serviceConnection: ServiceConnection,
    private val deathRecipient: IBinder.DeathRecipient,
    private val aliveFlag: AtomicBoolean,
    private val exitedDeferred: CompletableDeferred<Unit>,
) : CoreHostSlotConnection {
    private val unbound = AtomicBoolean(false)
    private val callbackLock = Any()
    @Volatile private var activeSessionId: String? = null
    @Volatile private var activeFailureCallback: ((String) -> Unit)? = null
    @Volatile private var turboActiveFlag: Boolean = false

    override val isTurboActive: Boolean
        get() = turboActiveFlag && activeSessionId != null && isAlive

    init {
        exitedDeferred.invokeOnCompletion {
            val cb = synchronized(callbackLock) {
                if (activeSessionId != null) {
                    activeSessionId = null
                    activeFailureCallback.also { activeFailureCallback = null }
                } else {
                    null
                }
            }
            if (cb != null) {
                runCatching { cb("core_process_died") }
            }
        }
    }

    override val hostPid: Int
        get() = runCatching { proxy.hostPid }.getOrDefault(-1)

    override val loadedModuleSha256: String?
        get() = runCatching { proxy.loadedModuleSha256 }.getOrNull()?.takeIf { it.isNotEmpty() }

    override val isAlive: Boolean
        get() = aliveFlag.get() && proxy.asBinder().isBinderAlive

    override suspend fun describeAndSelfTest(
        moduleId: CoreModuleId,
        libraryPath: String,
        expectedSha256: String,
        hostApiVersion: Int,
    ): HostProbeOutcome = withContext(Dispatchers.IO) {
        val descBundle = runCatching {
            proxy.describeModule(moduleId.wireId, libraryPath, expectedSha256, hostApiVersion)
        }.getOrElse { throw CoreHostException("core_process_died", "IPC error in describeModule", it) }
        if (!descBundle.getBoolean(CoreHostService.KEY_OK, false)) {
            val code = descBundle.getString(CoreHostService.KEY_ERROR_CODE) ?: "load_failed"
            throw CoreHostException(code, "Core module describe failed: $code")
        }
        val descJson = descBundle.getString(CoreHostService.KEY_JSON)
            ?: throw CoreHostException("load_failed", "Missing describe payload")
        val desc = try {
            CoreNativeBridge.WIRE_JSON.decodeFromString(NativeDescribeInfo.serializer(), descJson)
        } catch (error: Exception) {
            throw CoreHostException("load_failed", "Malformed describe payload", error)
        }

        val testBundle = runCatching {
            proxy.selfTestModule(moduleId.wireId, libraryPath, expectedSha256, hostApiVersion)
        }.getOrElse { throw CoreHostException("core_process_died", "IPC error in selfTestModule", it) }
        if (!testBundle.getBoolean(CoreHostService.KEY_OK, false)) {
            val code = testBundle.getString(CoreHostService.KEY_ERROR_CODE) ?: "self_test_failed"
            throw CoreHostException(code, "Core module selfTest failed: $code")
        }
        val testJson = testBundle.getString(CoreHostService.KEY_JSON)
            ?: throw CoreHostException("self_test_failed", "Missing selfTest payload")
        val testOut = try {
            CoreNativeBridge.WIRE_JSON.decodeFromString(NativeSelfTestOutput.serializer(), testJson)
        } catch (error: Exception) {
            throw CoreHostException("self_test_failed", "Malformed selfTest payload", error)
        }
        if (!testOut.ok) {
            throw CoreHostException("self_test_failed", "Core module selfTest returned ok=false")
        }
        HostProbeOutcome(describe = desc, selfTest = testOut)
    }

    override suspend fun startSession(
        sessionId: String,
        moduleId: CoreModuleId,
        libraryPath: String,
        expectedSha256: String,
        hostApiVersion: Int,
        configSchema: Int,
        configJson: String,
        protectAndBind: (FileDescriptor) -> Boolean,
        primaryTransport: TsubasaTransport,
        alternatePath: TsubasaSecondaryPath?,
        onTerminalFailure: (String) -> Unit,
    ): HostStartOutcome = withContext(Dispatchers.IO) {
        activeSessionId = sessionId
        activeFailureCallback = onTerminalFailure

        val protectorBinder = object : ICoreSocketProtector.Stub() {
            override fun turboActive(cbSessionId: String?, active: Boolean) {
                if (cbSessionId == sessionId && activeSessionId == sessionId) {
                    turboActiveFlag = active
                    alternatePath?.setActive(active)
                }
            }

            override fun protectAndBindFd(
                cbSessionId: String?,
                socketFd: ParcelFileDescriptor?,
                alternate: Boolean,
            ): Int {
                if (socketFd == null) return 0
                try {
                    // Reject late callbacks from retired/old session owners!
                    if (cbSessionId != sessionId || activeSessionId != sessionId) return 0
                    return runCatching {
                        bindCoreSocket(socketFd.fileDescriptor, primaryTransport, protectAndBind, alternate, alternatePath)
                            .takeIf { activeSessionId == sessionId } ?: 0
                    }.getOrDefault(0)
                } finally {
                    runCatching { socketFd.close() }
                }
            }
        }

        val callbackBinder = object : ICoreSessionCallback.Stub() {
            override fun onTerminalFailure(cbSessionId: String?, errorCode: String?) {
                // Reject late terminal callbacks from retired/old session owners!
                val cb = synchronized(callbackLock) {
                    if (cbSessionId == null || cbSessionId != activeSessionId) return
                    activeSessionId = null
                    activeFailureCallback.also { activeFailureCallback = null }
                }
                val code = errorCode?.takeIf { CoreHostValidation.ERROR_CODE_REGEX.matches(it) }
                    ?: "core_process_crashed"
                if (cb != null) runCatching { cb(code) }
            }
        }

        val result = runCatching {
            proxy.startSession(
                sessionId,
                moduleId.wireId,
                libraryPath,
                expectedSha256,
                hostApiVersion,
                configSchema,
                configJson,
                protectorBinder,
                callbackBinder,
            )
        }.getOrElse { error ->
            activeSessionId = null
            activeFailureCallback = null
            throw CoreHostException("core_process_died", "IPC failure in startSession", error)
        }

        if (!result.getBoolean(CoreHostService.KEY_OK, false)) {
            activeSessionId = null
            activeFailureCallback = null
            val code = result.getString(CoreHostService.KEY_ERROR_CODE) ?: "handshake_failed"
            throw CoreHostException(code, "Core host startSession failed: $code")
        }

        val host = result.getString(CoreHostService.KEY_PROXY_HOST).orEmpty()
        val port = result.getInt(CoreHostService.KEY_PROXY_PORT, 0)
        val user = result.getString(CoreHostService.KEY_PROXY_USER).orEmpty()
        val pass = result.getString(CoreHostService.KEY_PROXY_PASS).orEmpty()
        val endpoint = try {
            LocalProxyEndpoint(host, port, user, pass)
        } catch (error: Exception) {
            stopSession(sessionId)
            throw CoreHostException("bind_failed", "Core host returned invalid loopback proxy endpoint", error)
        }

        HostStartOutcome(
            proxyEndpoint = endpoint,
            moduleBuild = result.getString(CoreHostService.KEY_MODULE_BUILD).orEmpty(),
            upstreamVersion = result.getString(CoreHostService.KEY_UPSTREAM_VERSION).orEmpty(),
        )
    }

    override suspend fun getStats(sessionId: String): NativeStatsOutput? = withContext(Dispatchers.IO) {
        if (activeSessionId != sessionId) return@withContext null
        val bundle = runCatching { proxy.getStats(sessionId) }.getOrNull() ?: return@withContext null
        if (!bundle.getBoolean(CoreHostService.KEY_OK, false)) return@withContext null
        val json = bundle.getString(CoreHostService.KEY_JSON) ?: return@withContext null
        runCatching {
            CoreNativeBridge.WIRE_JSON.decodeFromString(NativeStatsOutput.serializer(), json)
        }.getOrNull()
    }

    override suspend fun notifyNetworkChanged(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        if (activeSessionId != sessionId) return@withContext false
        runCatching { proxy.notifyNetworkChanged(sessionId) }.getOrDefault(false)
    }

    override suspend fun notifyWake(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        if (activeSessionId != sessionId) return@withContext false
        runCatching { proxy.notifyWake(sessionId) }.getOrDefault(false)
    }

    override suspend fun setPowerMode(sessionId: String, modeFlags: Int): Boolean = withContext(Dispatchers.IO) {
        if (activeSessionId != sessionId) return@withContext false
        runCatching { proxy.setPowerMode(sessionId, modeFlags) }.getOrDefault(false)
    }

    override suspend fun stopSession(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        if (activeSessionId == sessionId) {
            activeSessionId = null
            activeFailureCallback = null
            turboActiveFlag = false
        }
        runCatching { proxy.stopSession(sessionId) }.getOrDefault(false)
    }

    override suspend fun shutdownAndAwaitExit(timeoutMs: Long): Boolean {
        activeSessionId = null
        activeFailureCallback = null
        turboActiveFlag = false
        withContext(Dispatchers.IO) {
            runCatching { proxy.shutdownProcess() }
        }
        val died = withTimeoutOrNull(timeoutMs) {
            exitedDeferred.await()
            true
        } ?: false
        unbind()
        return died
    }

    override fun unbind() {
        if (!unbound.compareAndSet(false, true)) return
        activeSessionId = null
        activeFailureCallback = null
        turboActiveFlag = false
        runCatching { proxy.asBinder().unlinkToDeath(deathRecipient, 0) }
        runCatching { appContext.unbindService(serviceConnection) }
    }
}

/** A positive JNI result is proof that this descriptor was actually protected and bound. */
internal fun bindCoreSocket(
    fd: FileDescriptor,
    primaryTransport: TsubasaTransport,
    protectAndBind: (FileDescriptor) -> Boolean,
    alternate: Boolean,
    alternatePath: TsubasaSecondaryPath?,
): Int {
    val result = if (alternate && alternatePath != null) {
        alternatePath.bindTransport(fd, primaryTransport)
    } else {
        primaryTransport.takeIf { protectAndBind(fd) }
    }
    return result?.code ?: 0
}
