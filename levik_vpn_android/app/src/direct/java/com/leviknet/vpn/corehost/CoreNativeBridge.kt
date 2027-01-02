package com.leviknet.vpn.corehost

import com.leviknet.vpn.core.telemetry.TurboDiagnostics
import com.leviknet.vpn.core.telemetry.TurboMetrics
import androidx.annotation.Keep
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Callback interface invoked from `levik_core_host_jni.c` on Go OS threads.
 * Annotated with `@Keep` so R8/ProGuard never renames or strips JNI callback targets.
 */
@Keep
interface CoreNativeCallbacks {
    @Keep
    fun onProtectFd(fd: Int): Boolean

    @Keep
    fun onProtectAlternateFd(fd: Int): Boolean

    @Keep
    fun onProtectClassifiedFd(fd: Int, alternate: Boolean): Int

    @Keep
    fun onNativeEvent(handle: Long, eventJson: String)
}

data class NativeCallResult(
    val code: Int,
    val outJson: String?,
    val errJson: String?,
)

data class NativePrepareResult(
    val code: Int,
    val handle: Long,
    val outJson: String?,
    val errJson: String?,
)

data class NativeVoidResult(
    val code: Int,
    val errJson: String?,
)

@Serializable
data class NativeErrorPayload(
    val code: String = "internal_error",
    val message: String = "",
)

@Serializable
data class NativeDescribeInfo(
    val hostApi: Int,
    val moduleId: String,
    val levikBuild: String,
    val buildMarker: String = "",
    val upstreamVersion: String,
    val upstreamWireProtocol: Int = 0,
    val supportedConfigSchemas: List<Int> = emptyList(),
    val supportedGenerations: List<String> = emptyList(),
    val capabilities: List<String> = emptyList(),
    val supportedPresets: List<String> = emptyList(),
    val abi: String = "",
    val fecKernel: String = "",
    val selfTestSignature: String = "",
)

@Serializable
data class NativeSelfTestOutput(
    val ok: Boolean,
    val moduleId: String = "",
    val levikBuild: String = "",
    val buildMarker: String = "",
    val selfTestSignature: String = "",
    val checks: List<String> = emptyList(),
    val elapsedMs: Long = 0L,
)

@Serializable
data class NativePrepareOutput(
    val sessionId: String,
    val listenHost: String,
    val listenPort: Int,
    val socksUsername: String,
    val socksPassword: String,
) {
    override fun toString(): String =
        "NativePrepareOutput(sessionId=$sessionId, listenHost=$listenHost, listenPort=$listenPort)"
}

@Serializable
data class NativeStartOutput(
    val connected: Boolean,
    val listenHost: String,
    val listenPort: Int,
    val activeEndpoint: String = "",
    val wireProtocol: Int = 0,
    val negotiatedCapabilities: List<String> = emptyList(),
    val rttMs: Int = 0,
)

@Serializable
data class NativeStatsOutput(
    val state: String = "stopped",
    val connected: Boolean = false,
    val uptimeMs: Long = 0L,
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val activeStreams: Int = 0,
    val activeUdpAssociations: Int = 0,
    val minRttMs: Int = 0,
    val lastRttMs: Int = 0,
    val lossPct: Double = 0.0,
    val fecOverheadPct: Int? = null,
    val deliveredPackets: Long = 0L,
    val recoveredPackets: Long = 0L,
    val securedPq: Boolean = false,
    val droppedRawPackets: Long = 0L,
    val authFailures: Long = 0L,
    val protectFailures: Long = 0L,
    val turboState: String? = null,
    val turboReason: String? = null,
    val turboBytesUp: Long = 0L,
    val turboBytesDown: Long = 0L,
    val turboAttempts: Long = 0L,
    val turboMetrics: JsonElement? = null,
    val lastErrorCode: String = "",
)

// Decode the optional extension separately so a malformed metric cannot discard all legacy stats.
internal fun NativeStatsOutput.turboDiagnostics(): TurboDiagnostics? = turboState?.let { state ->
    val metrics = turboMetrics?.let { element ->
        runCatching { CoreNativeBridge.WIRE_JSON.decodeFromJsonElement(TurboMetrics.serializer(), element) }
            .getOrNull()?.takeIf { it.validAfter() }
    }
    TurboDiagnostics(state, turboReason, turboBytesUp, turboBytesDown, turboAttempts, metrics = metrics)
}

@Serializable
data class NativeEventPayload(
    val type: String = "",
    val code: String = "",
)

/**
 * Abstraction over the immutable JNI Host API v1 bridge so unit tests and Experiment A
 * harnesses can exercise lifecycle, callbacks, and failures on JVM without Android hardware.
 */
interface NativeModuleDriver {
    fun loadModule(verifiedPath: String): Int
    fun loadedPath(): String?
    fun describe(): NativeCallResult
    fun selfTest(paramsJson: String): NativeCallResult
    fun prepare(configJson: String, callbacks: CoreNativeCallbacks): NativePrepareResult
    fun start(handle: Long, timeoutMs: Int): NativeCallResult
    fun stats(handle: Long): NativeCallResult
    fun networkChanged(handle: Long, timeoutMs: Int): NativeVoidResult
    fun wake(handle: Long, timeoutMs: Int): NativeVoidResult
    fun setPowerMode(handle: Long, modeFlags: Int): Int = CoreNativeBridge.ERR_OK
    fun stop(handle: Long, timeoutMs: Int): NativeVoidResult
}

/**
 * Direct JNI bridge binding to `liblevikcorehost.so` (`app/src/direct/cpp/levik_core_host_jni.c`).
 */
object CoreNativeBridge : NativeModuleDriver {
    private const val BRIDGE_LIB_NAME = "levikcorehost"

    const val ERR_OK = 0
    const val ERR_INVALID_ARG = 1
    const val ERR_INVALID_CONFIG = 2
    const val ERR_UNSUPPORTED_SCHEMA = 3
    const val ERR_UNSUPPORTED_GENERATION = 4
    const val ERR_INVALID_HANDLE = 5
    const val ERR_WRONG_STATE = 6
    const val ERR_BIND_FAILED = 7
    const val ERR_PROTECT_FAILED = 8
    const val ERR_HANDSHAKE_FAILED = 9
    const val ERR_TIMEOUT = 10
    const val ERR_CAPABILITY_MISSING = 11
    const val ERR_SELF_TEST_FAILED = 12
    const val ERR_BUSY = 13
    const val ERR_INTERNAL = 14

    const val HOST_ERR_NOT_LOADED = 100
    const val HOST_ERR_ALREADY_LOADED_DIFFERENT = 101
    const val HOST_ERR_DLOPEN_FAILED = 102
    const val HOST_ERR_SYMBOL_MISSING = 103
    const val HOST_ERR_ABI_MISMATCH = 104

    internal val WIRE_JSON = Json {
        ignoreUnknownKeys = true
        isLenient = false
        explicitNulls = false
    }

    @Volatile
    private var libraryLoaded = false

    private fun ensureBridgeLoaded() {
        if (libraryLoaded) return
        synchronized(this) {
            if (!libraryLoaded) {
                System.loadLibrary(BRIDGE_LIB_NAME)
                libraryLoaded = true
            }
        }
    }

    override fun loadModule(verifiedPath: String): Int {
        ensureBridgeLoaded()
        return nativeLoadModule(verifiedPath)
    }

    override fun loadedPath(): String? {
        if (!libraryLoaded) return null
        return nativeGetLoadedPath()
    }

    override fun describe(): NativeCallResult {
        ensureBridgeLoaded()
        val raw = nativeDescribe() ?: return NativeCallResult(ERR_INTERNAL, null, null)
        return NativeCallResult(
            code = raw.getOrNull(0)?.toIntOrNull() ?: ERR_INTERNAL,
            outJson = raw.getOrNull(1),
            errJson = raw.getOrNull(2),
        )
    }

    override fun selfTest(paramsJson: String): NativeCallResult {
        ensureBridgeLoaded()
        val raw = nativeSelfTest(paramsJson) ?: return NativeCallResult(ERR_INTERNAL, null, null)
        return NativeCallResult(
            code = raw.getOrNull(0)?.toIntOrNull() ?: ERR_INTERNAL,
            outJson = raw.getOrNull(1),
            errJson = raw.getOrNull(2),
        )
    }

    override fun prepare(configJson: String, callbacks: CoreNativeCallbacks): NativePrepareResult {
        ensureBridgeLoaded()
        val raw = nativePrepare(configJson, callbacks)
            ?: return NativePrepareResult(ERR_INTERNAL, 0L, null, null)
        return NativePrepareResult(
            code = raw.getOrNull(0)?.toIntOrNull() ?: ERR_INTERNAL,
            handle = raw.getOrNull(1)?.toULongOrNull()?.toLong() ?: 0L,
            outJson = raw.getOrNull(2),
            errJson = raw.getOrNull(3),
        )
    }

    override fun start(handle: Long, timeoutMs: Int): NativeCallResult {
        ensureBridgeLoaded()
        val raw = nativeStart(handle, timeoutMs) ?: return NativeCallResult(ERR_INTERNAL, null, null)
        return NativeCallResult(
            code = raw.getOrNull(0)?.toIntOrNull() ?: ERR_INTERNAL,
            outJson = raw.getOrNull(1),
            errJson = raw.getOrNull(2),
        )
    }

    override fun stats(handle: Long): NativeCallResult {
        ensureBridgeLoaded()
        val raw = nativeStats(handle) ?: return NativeCallResult(ERR_INTERNAL, null, null)
        return NativeCallResult(
            code = raw.getOrNull(0)?.toIntOrNull() ?: ERR_INTERNAL,
            outJson = raw.getOrNull(1),
            errJson = raw.getOrNull(2),
        )
    }

    override fun networkChanged(handle: Long, timeoutMs: Int): NativeVoidResult {
        ensureBridgeLoaded()
        val raw = nativeNetworkChanged(handle, timeoutMs) ?: return NativeVoidResult(ERR_INTERNAL, null)
        return NativeVoidResult(
            code = raw.getOrNull(0)?.toIntOrNull() ?: ERR_INTERNAL,
            errJson = raw.getOrNull(1),
        )
    }

    override fun wake(handle: Long, timeoutMs: Int): NativeVoidResult {
        ensureBridgeLoaded()
        val raw = nativeWake(handle, timeoutMs) ?: return NativeVoidResult(ERR_INTERNAL, null)
        return NativeVoidResult(
            code = raw.getOrNull(0)?.toIntOrNull() ?: ERR_INTERNAL,
            errJson = raw.getOrNull(1),
        )
    }

    override fun setPowerMode(handle: Long, modeFlags: Int): Int {
        ensureBridgeLoaded()
        return nativeSetPowerMode(handle, modeFlags)
    }

    override fun stop(handle: Long, timeoutMs: Int): NativeVoidResult {
        ensureBridgeLoaded()
        val raw = nativeStop(handle, timeoutMs) ?: return NativeVoidResult(ERR_INTERNAL, null)
        return NativeVoidResult(
            code = raw.getOrNull(0)?.toIntOrNull() ?: ERR_INTERNAL,
            errJson = raw.getOrNull(1),
        )
    }

    internal fun stableErrorCode(rc: Int, errJson: String?): String {
        val parsed = errJson?.let {
            runCatching { WIRE_JSON.decodeFromString(NativeErrorPayload.serializer(), it) }.getOrNull()
        }
        val candidate = parsed?.code?.takeIf { CoreHostValidation.ERROR_CODE_REGEX.matches(it) }
        if (candidate != null) return candidate
        return when (rc) {
            ERR_INVALID_ARG -> "invalid_arg"
            ERR_INVALID_CONFIG -> "invalid_config"
            ERR_UNSUPPORTED_SCHEMA -> "unsupported_schema"
            ERR_UNSUPPORTED_GENERATION -> "unsupported_generation"
            ERR_INVALID_HANDLE -> "invalid_handle"
            ERR_WRONG_STATE -> "wrong_state"
            ERR_BIND_FAILED -> "bind_failed"
            ERR_PROTECT_FAILED -> "protect_failed"
            ERR_HANDSHAKE_FAILED -> "handshake_failed"
            ERR_TIMEOUT -> "timeout"
            ERR_CAPABILITY_MISSING -> "capability_missing"
            ERR_SELF_TEST_FAILED -> "self_test_failed"
            ERR_BUSY -> "busy"
            HOST_ERR_NOT_LOADED -> "core_not_loaded"
            HOST_ERR_ALREADY_LOADED_DIFFERENT -> "core_process_reload_required"
            HOST_ERR_DLOPEN_FAILED -> "core_dlopen_failed"
            HOST_ERR_SYMBOL_MISSING -> "core_symbol_missing"
            HOST_ERR_ABI_MISMATCH -> "core_abi_mismatch"
            else -> "internal_error"
        }
    }

    @JvmStatic private external fun nativeLoadModule(path: String): Int
    @JvmStatic private external fun nativeGetLoadedPath(): String?
    @JvmStatic private external fun nativeDescribe(): Array<String?>?
    @JvmStatic private external fun nativeSelfTest(paramsJson: String): Array<String?>?
    @JvmStatic private external fun nativePrepare(configJson: String, callbacks: CoreNativeCallbacks): Array<String?>?
    @JvmStatic private external fun nativeStart(handle: Long, timeoutMs: Int): Array<String?>?
    @JvmStatic private external fun nativeStats(handle: Long): Array<String?>?
    @JvmStatic private external fun nativeNetworkChanged(handle: Long, timeoutMs: Int): Array<String?>?
    @JvmStatic private external fun nativeWake(handle: Long, timeoutMs: Int): Array<String?>?
    @JvmStatic private external fun nativeSetPowerMode(handle: Long, modeFlags: Int): Int
    @JvmStatic private external fun nativeStop(handle: Long, timeoutMs: Int): Array<String?>?
}
