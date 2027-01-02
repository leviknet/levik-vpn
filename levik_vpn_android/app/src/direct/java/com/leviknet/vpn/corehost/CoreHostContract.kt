package com.leviknet.vpn.corehost

import com.leviknet.vpn.core.telemetry.CoreUpdateObservation
import com.leviknet.vpn.core.telemetry.TurboDiagnostics
import com.leviknet.vpn.vpn.LocalProxyEndpoint
import com.leviknet.vpn.vpn.TsubasaTransport
import java.io.FileDescriptor
import kotlinx.coroutines.flow.StateFlow

enum class CoreModuleId(
    val wireId: String,
    val defaultLibraryFileName: String,
) {
    TSUBASA("tsubasa", "liblevik_core_tsubasa.so"),
    TUIC("tuic", "liblevik_core_tuic.so"),
    TRUSTTUNNEL("trusttunnel", "liblevik_core_trusttunnel.so"),
    ;

    companion object {
        fun fromWireId(value: String): CoreModuleId? = entries.firstOrNull { it.wireId == value }
    }
}

enum class CoreSessionMode {
    PRIMARY,
    PROBE,
}

enum class CoreFallbackReason(val code: String) {
    NONE("none"),
    LOAD_FAILED("load_failed"),
    SELF_TEST_FAILED("self_test_failed"),
    CRASHED("crashed"),
    DENIED_BY_POLICY("denied_by_policy"),
    INCOMPATIBLE_WITH_APK("incompatible_with_apk"),
    UNSUPPORTED_ABI("unsupported_abi"),
    ;

    companion object {
        fun fromCode(code: String?): CoreFallbackReason =
            entries.firstOrNull { it.code == code } ?: NONE
    }
}

enum class CoreModuleLifecycleState {
    DISABLED,
    BUILT_IN_ACTIVE,
    DYNAMIC_ACTIVE,
    READY_FOR_NEXT_CONNECT,
    FALLBACK_ACTIVE,
    UNAVAILABLE_DENIED,
}

data class CoreModuleCapabilities(
    val moduleId: CoreModuleId,
    val enabled: Boolean,
    val hostApiVersion: Int,
    val supportedConfigSchemas: Set<Int>,
    val workingGenerations: Set<String>,
    val fallbackGenerations: Set<String>,
    val advertisedGenerations: List<String>,
    val capabilities: Set<String>,
    val hasRunnableModule: Boolean,
    val activeModuleSha256: String?,
    val stagedCandidateSha256: String?,
    val stagedCandidateGenerations: Set<String>,
)

data class CoreSessionRequest(
    val moduleId: CoreModuleId = CoreModuleId.TSUBASA,
    /** Correlates the single automatic fallback budget per connect attempt. */
    val attemptId: String,
    val configSchema: Int = 1,
    /** Validated minimal transport config JSON (never cabinet tokens, full profiles, or update keys). */
    val configJson: String,
    /** Server protocol generation token matching `^[a-z0-9][a-z0-9._-]{0,31}$`. */
    val serverGeneration: String,
    val requiredCapabilities: Set<String> = emptySet(),
    /** Optional server assignment identifier recorded with moduleHash in launch journal. */
    val assignmentId: String? = null,
    val mode: CoreSessionMode = CoreSessionMode.PRIMARY,
    /** Synchronously protects and binds each outbound socket fd before connect(). */
    val protectAndBind: (FileDescriptor) -> Boolean,
    val alternatePath: com.leviknet.vpn.vpn.TsubasaSecondaryPath? = null,
    val primaryTransport: TsubasaTransport = TsubasaTransport.OTHER,
    /** Stable non-secret error code callback if the child host fails after startSession() returns. */
    val onTerminalFailure: (errorCode: String) -> Unit = {},
) {
    init {
        require(attemptId.isNotBlank() && attemptId.length <= 128) { "Invalid attemptId" }
        require(configSchema >= 1) { "Invalid configSchema" }
        require(CoreHostValidation.GENERATION_REGEX.matches(serverGeneration)) {
            "Invalid serverGeneration token"
        }
        require(requiredCapabilities.size <= CoreHostValidation.MAX_CAPABILITIES) {
            "Too many requiredCapabilities"
        }
        require(requiredCapabilities.all { CoreHostValidation.CAPABILITY_REGEX.matches(it) }) {
            "Invalid requiredCapabilities token"
        }
        if (assignmentId != null) {
            require(assignmentId.isNotBlank() && assignmentId.length <= 128) {
                "Invalid assignmentId"
            }
        }
    }
}

data class CoreSessionStats(
    val rxBytes: Long,
    val txBytes: Long,
    val activeStreams: Int,
    val uptimeMs: Long,
    val connected: Boolean,
    val moduleBuild: String,
    val moduleSha256: String,
    val fecOverheadPct: Int? = null,
    val lossPct: Int? = null,
    val rttMs: Int? = null,
    val turbo: TurboDiagnostics? = null,
)

interface CoreSessionHandle : AutoCloseable {
    val sessionId: String
    val moduleId: CoreModuleId
    val moduleSha256: String
    val moduleBuild: String
    val runtimeBuild: String? get() = moduleBuild
    val moduleVersion: String
    val moduleSource: String get() = "builtin"
    val moduleRevision: Long get() = 0L
    val update: CoreUpdateObservation? get() = null
    val abi: String
    val hostApiVersion: Int
    val isCandidateTrial: Boolean
    val usedFallback: Boolean
    val fallbackReason: CoreFallbackReason
    val proxyEndpoint: LocalProxyEndpoint
    val isTurboActive: Boolean get() = false

    /**
     * Reports that a real end-to-end VPN path check succeeded (never call solely because
     * loopback TCP accepted). Starts the 60-second stability timer for candidate promotion.
     */
    fun reportPathVerified()

    suspend fun notifyNetworkChanged(): Boolean

    suspend fun notifyWake(): Boolean

    suspend fun setPowerMode(modeFlags: Int): Boolean = true

    suspend fun stats(): CoreSessionStats?

    /**
     * Stops the session cleanly.
     * @param voluntary true for user disconnect / server switch / normal stop (never penalizes candidate trial).
     * @param failureCode non-null stable error code if stopped because of a transport/module failure.
     */
    fun stop(voluntary: Boolean = true, failureCode: String? = null)

    override fun close() = stop(voluntary = true)
}

data class CoreModuleStatus(
    val moduleId: CoreModuleId,
    val enabled: Boolean,
    val state: CoreModuleLifecycleState,
    val activeVersion: String?,
    val activeBuild: String?,
    val activeIsBuiltIn: Boolean,
    val stagedVersion: String?,
    val stagedBuild: String?,
    val readyForNextConnection: Boolean,
    val lastFallbackReason: CoreFallbackReason = CoreFallbackReason.NONE,
    val backgroundDownloadsEnabled: Boolean,
    val unmeteredOnly: Boolean,
    val lastCheckedAtEpochMs: Long? = null,
)

class CoreHostException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    init {
        require(CoreHostValidation.ERROR_CODE_REGEX.matches(code)) {
            "Invalid CoreHostException code: $code"
        }
    }
}

interface CoreHostClient {
    fun capabilities(moduleId: CoreModuleId = CoreModuleId.TSUBASA): CoreModuleCapabilities

    fun isModuleSupported(moduleId: CoreModuleId = CoreModuleId.TSUBASA): Boolean

    fun supportsEndpoint(
        moduleId: CoreModuleId = CoreModuleId.TSUBASA,
        generation: String,
        requiredCapabilities: Set<String> = emptySet(),
    ): Boolean

    /** Returns true if [sha256] is present on the persisted verified denylist for [moduleId]. */
    fun isModuleHashDenied(
        moduleId: CoreModuleId = CoreModuleId.TSUBASA,
        sha256: String,
    ): Boolean = false

    suspend fun startSession(request: CoreSessionRequest): CoreSessionHandle

    fun observeStatus(moduleId: CoreModuleId = CoreModuleId.TSUBASA): StateFlow<CoreModuleStatus>

    fun currentStatus(moduleId: CoreModuleId = CoreModuleId.TSUBASA): CoreModuleStatus

    fun setBackgroundDownloadsEnabled(enabled: Boolean)

    fun isBackgroundDownloadsEnabled(): Boolean

    fun setUnmeteredOnly(unmeteredOnly: Boolean)

    fun isUnmeteredOnly(): Boolean

    /** Enables/disables background core-module OTA fetching (wired from RemoteConfig; defaults OFF). */
    fun setOptionalCoreModules(tuic: Boolean, trustTunnel: Boolean) = Unit
    fun setRemoteCoreUpdatesEnabled(enabled: Boolean)

    /** Lightweight rate-limited hint from remote config; never authorizes execution. */
    fun notifyCatalogRevisionHint(moduleId: CoreModuleId, revision: Long?)

    /** Convenience overload for RemoteConfig `coreCatalogRevisions` map. */
    fun notifyCatalogRevisionHints(revisions: Map<String, Long>) {
        revisions.forEach { (wireId, rev) ->
            CoreModuleId.fromWireId(wireId)?.let { notifyCatalogRevisionHint(it, rev) }
        }
    }

    /** Retires any idle isolated helper processes when no session needs them. */
    fun retireIdleSlots() = Unit
}

/** Bitmask flags passed to `levik_core_v1_set_power_mode` across Binder/JNI. */
object CorePowerMode {
    const val POWER_INTERACTIVE = 0
    const val POWER_SCREEN_OFF = 1
    const val POWER_DOZE_OR_SAVER = 2
    const val POWER_PRIMARY_CELL = 4

    fun flags(
        interactive: Boolean,
        deviceIdle: Boolean,
        powerSave: Boolean,
        primaryCellular: Boolean,
    ): Int {
        var result = POWER_INTERACTIVE
        if (!interactive) result = result or POWER_SCREEN_OFF
        if (deviceIdle || powerSave) result = result or POWER_DOZE_OR_SAVER
        if (primaryCellular) result = result or POWER_PRIMARY_CELL
        return result
    }
}

internal object CoreHostValidation {
    const val HOST_API_V1 = 1
    const val MAX_CAPABILITIES = 16
    const val MAX_GENERATIONS = 16
    const val MAX_CONFIG_JSON_BYTES = 8 * 1024
    val GENERATION_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,31}$")
    val CAPABILITY_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,31}$")
    val PRESET_ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,31}$")
    val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
    val ERROR_CODE_REGEX = Regex("^[a-z0-9_]{1,96}$")
    val MODULE_VERSION_REGEX = Regex("^[0-9A-Za-z._+-]{1,32}$")
    val SUPPORTED_ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64")
    val ALLOWED_TSUBASA_PRESETS = setOf(
        "balanced-v1",
        "lossy-v1",
        "low-overhead-v1",
        "quic-look-v1",
    )
}
