package com.leviknet.vpn.corehost

import com.leviknet.vpn.vpn.TsubasaTransport
import java.net.InetAddress
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Validated minimal Tsubasa runtime configuration sent to the isolated CoreHostService.
 * Never carries cabinet sessions, full profiles, or update keys.
 * `host` MUST be a literal IPv4 or IPv6 address (resolved on the bound physical Network
 * prior to constructing this config to prevent unprotected cgo DNS leaks).
 */
@Serializable
data class TsubasaCoreConfig(
    val schema: Int = 1,
    val sessionId: String,
    val generation: String = DEFAULT_GENERATION,
    val host: String,
    val ports: List<Int>,
    val psk: String,
    val presetId: String = DEFAULT_PRESET_ID,
    val requiredCapabilities: List<String> = DEFAULT_REQUIRED_CAPABILITIES,
    val keepaliveMs: Int = DEFAULT_KEEPALIVE_MS,
    val connWindowBytes: Int = DEFAULT_CONN_WINDOW_BYTES,
    val logLevel: String = DEFAULT_LOG_LEVEL,
) {
    init {
        validate()
    }

    fun validate() {
        require(schema == 1) { "Unsupported Tsubasa config schema: $schema" }
        require(sessionId.matches(SESSION_ID_REGEX)) { "Invalid sessionId" }
        require(CoreHostValidation.GENERATION_REGEX.matches(generation)) { "Invalid generation" }
        require(isNumericIpLiteral(host)) { "Tsubasa host must be a literal IPv4 or IPv6 address" }
        require(ports.isNotEmpty() && ports.size <= MAX_PORTS) { "Invalid Tsubasa ports count" }
        require(ports.all { it in 1..65_535 } && ports.distinct().size == ports.size) {
            "Invalid or duplicate Tsubasa ports"
        }
        require(isValidRaw32ByteBase64UrlPsk(psk)) { "Invalid Tsubasa 32-byte base64url PSK" }
        require(presetId in CoreHostValidation.ALLOWED_TSUBASA_PRESETS) {
            "Unsupported Tsubasa presetId"
        }
        require(requiredCapabilities.isNotEmpty() && requiredCapabilities.size <= CoreHostValidation.MAX_CAPABILITIES) {
            "Invalid requiredCapabilities count"
        }
        require(requiredCapabilities.all { CoreHostValidation.CAPABILITY_REGEX.matches(it) }) {
            "Invalid capability token"
        }
        require(keepaliveMs in 1_000..120_000) { "Invalid keepaliveMs" }
        require(connWindowBytes in 65_536..67_108_864) { "Invalid connWindowBytes" }
        require(logLevel in ALLOWED_LOG_LEVELS) { "Invalid logLevel" }
    }

    fun toValidatedJson(): String {
        validate()
        val encoded = STRICT_JSON.encodeToString(this)
        require(encoded.toByteArray(Charsets.UTF_8).size <= CoreHostValidation.MAX_CONFIG_JSON_BYTES) {
            "Tsubasa config exceeds maximum size"
        }
        return encoded
    }

    /** Never include secrets in toString(). */
    override fun toString(): String =
        "TsubasaCoreConfig(schema=$schema, sessionId=$sessionId, generation=$generation, ports=${ports.size}, presetId=$presetId)"

    companion object {
        const val DEFAULT_GENERATION = "gen2"
        const val DEFAULT_PRESET_ID = "balanced-v1"
        const val DEFAULT_KEEPALIVE_MS = 30_000
        const val CELLULAR_KEEPALIVE_MS = 30_000
        const val WIFI_KEEPALIVE_MS = 45_000
        const val DEFAULT_CONN_WINDOW_BYTES = 8 * 1024 * 1024
        const val DEFAULT_LOG_LEVEL = "warn"
        const val MAX_PORTS = 8
        val DEFAULT_REQUIRED_CAPABILITIES = listOf("streams", "datagrams")

        /** Transport-aware keepalive within Host API v1 bounds (5_000..60_000 ms). */
        internal fun keepaliveMsForTransport(transport: TsubasaTransport): Int = when (transport) {
            TsubasaTransport.WIFI -> WIFI_KEEPALIVE_MS
            TsubasaTransport.MOBILE -> CELLULAR_KEEPALIVE_MS
            TsubasaTransport.OTHER -> DEFAULT_KEEPALIVE_MS
        }

        private val SESSION_ID_REGEX = Regex("^[A-Za-z0-9._-]{1,96}$")
        private val BASE64URL_43_REGEX = Regex("^[A-Za-z0-9_-]{43}$")
        private val ALLOWED_LOG_LEVELS = setOf("error", "warn", "info")
        private val STRICT_JSON = Json {
            ignoreUnknownKeys = false
            isLenient = false
            encodeDefaults = true
            explicitNulls = false
        }

        internal fun isValidRaw32ByteBase64UrlPsk(value: String): Boolean {
            if (!BASE64URL_43_REGEX.matches(value)) return false
            val decoded = runCatching { Base64.getUrlDecoder().decode(value) }.getOrNull() ?: return false
            if (decoded.size != 32) return false
            return Base64.getUrlEncoder().withoutPadding().encodeToString(decoded) == value
        }

        internal fun isNumericIpLiteral(value: String): Boolean {
            if (value.isBlank() || value.length > 45) return false
            if (!value.contains('.') && !value.contains(':')) return false
            if (!value.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == '.' || it == ':' }) {
                return false
            }
            return runCatching {
                val parsed = InetAddress.getByName(value)
                parsed.address.size == 4 || parsed.address.size == 16
            }.getOrDefault(false)
        }
    }
}

/**
 * Validates minimal transport config payloads before they cross Binder into an isolated host process.
 */
internal object CoreConfigBoundaryValidator {
    private val STRICT_JSON = Json {
        ignoreUnknownKeys = false
        isLenient = false
        explicitNulls = false
    }

    private val FORBIDDEN_KEYS = setOf(
        "sessionToken",
        "accessToken",
        "refreshToken",
        "cabinetSession",
        "cabinetUrl",
        "updateUrl",
        "updateKey",
        "signingKey",
        "profile",
        "subscriptionUrl",
        "hwid",
        "telegramId",
        "command",
        "shell",
        "script",
    )

    private fun validateHelper(protocol: String, config: JsonObject) {
        fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive
            .also { require(it.isString && it.content.isNotBlank()) }.content
        fun JsonObject.port(name: String) = getValue(name).jsonPrimitive.intOrNull ?: 0
        val token = Regex("[A-Za-z0-9_-]{24}")
        require(config.keys == setOf("log", "inbounds", "outbounds", "route"))
        val log = config.getValue("log").jsonObject
        require(log.keys == setOf("level", "timestamp") && log.text("level") in setOf("info", "warn"))
        val inbound = config.getValue("inbounds").jsonArray.single().jsonObject
        require(inbound.keys == setOf("type", "tag", "listen", "listen_port", "users"))
        require(inbound.text("type") == "socks" && inbound.text("tag") == "levik-$protocol-in")
        require(inbound.text("listen") == "127.0.0.1" && inbound.port("listen_port") in 1024..65535)
        val user = inbound.getValue("users").jsonArray.single().jsonObject
        require(user.keys == setOf("username", "password") && token.matches(user.text("username")))
        require(user.text("password").matches(Regex("[A-Za-z0-9_-]{48}")))
        val route = config.getValue("route").jsonObject
        require(route.size == 1 && route.text("final") == "levik-$protocol")
        val out = config.getValue("outbounds").jsonArray.single().jsonObject
        val allowed = setOf("type", "tag", "protect_path", "server", "server_port", "password", "idle_timeout", "tls")
        require(out.text("type") == protocol && out.text("tag") == "levik-$protocol")
        require(out.text("protect_path").matches(Regex("@levik_${protocol}_protect_${token.pattern}")))
        require(out.port("server_port") in 1..65535 && out.text("server").length <= 253)
        out.text("password")
        val tls = out.getValue("tls").jsonObject
        require(tls.getValue("enabled").jsonPrimitive.booleanOrNull == true)
        tls.text("server_name")
        if (protocol == "tuic") {
            require(out.keys == allowed + setOf("wake_path", "uuid", "congestion_control", "udp_relay_mode", "heartbeat", "idle_close"))
            require(out.text("wake_path").matches(Regex("@levik_tuic_wake_${token.pattern}")))
            require(tls.keys == setOf("enabled", "server_name", "alpn", "certificate"))
            require(tls.getValue("certificate").jsonArray.single().jsonPrimitive.content.isNotBlank())
        } else {
            require(out.keys == allowed + setOf("quic", "health_check", "username"))
            out.text("username")
            val quic = requireNotNull(out.getValue("quic").jsonPrimitive.booleanOrNull)
            require(tls.keys == if (quic) setOf("enabled", "server_name") else setOf("enabled", "server_name", "utls"))
            if (!quic) {
                val fingerprint = tls.getValue("utls").jsonObject
                require(fingerprint.keys == setOf("enabled", "fingerprint") && fingerprint.text("fingerprint") == "chrome")
            }
        }
    }

    fun validateForModule(
        moduleId: CoreModuleId,
        configSchema: Int,
        configJson: String,
    ) {
        val rawBytes = configJson.toByteArray(Charsets.UTF_8)
        if (rawBytes.isEmpty() || rawBytes.size > CoreHostValidation.MAX_CONFIG_JSON_BYTES) {
            throw CoreHostException("invalid_config", "Core config JSON size out of bounds")
        }
        val element = try {
            STRICT_JSON.parseToJsonElement(configJson) as? JsonObject
        } catch (error: Exception) {
            throw CoreHostException("invalid_config", "Core config JSON is malformed", error)
        } ?: throw CoreHostException("invalid_config", "Core config must be a JSON object")

        if (element.keys.any { it in FORBIDDEN_KEYS }) {
            throw CoreHostException("invalid_config", "Core config contains forbidden host-only fields")
        }

        when (moduleId) {
            CoreModuleId.TSUBASA -> {
                if (configSchema != 1) {
                    throw CoreHostException("unsupported_schema", "Unsupported Tsubasa config schema")
                }
                try {
                    val parsed = STRICT_JSON.decodeFromString(TsubasaCoreConfig.serializer(), configJson)
                    parsed.validate()
                } catch (error: Exception) {
                    throw CoreHostException("invalid_config", "Tsubasa config failed strict validation", error)
                }
            }
            CoreModuleId.TUIC,
            CoreModuleId.TRUSTTUNNEL,
            -> {
                if (configSchema != 1) {
                    throw CoreHostException("unsupported_schema", "Unsupported module config schema")
                }
                try {
                    validateHelper(moduleId.wireId, element)
                } catch (_: Exception) {
                    throw CoreHostException("invalid_config", "Invalid local helper configuration")
                }
            }
        }
    }
}

/**
 * Per-module adapter registration (Plan Section 7).
 * Tsubasa is enabled via feature flag; TUIC and TrustTunnel dynamic host adapters are
 * wired into Host API v1 and disabled by default until individually verified.
 */
data class CoreModuleAdapterDescriptor(
    val moduleId: CoreModuleId,
    val enabledByFeatureFlag: Boolean,
    val hostApiVersion: Int = CoreHostValidation.HOST_API_V1,
    val supportedConfigSchemas: Set<Int> = setOf(1),
    val defaultBuiltInGenerations: Set<String>,
    val defaultBuiltInCapabilities: Set<String>,
    val builtInLibraryName: String = moduleId.defaultLibraryFileName,
    val primaryProcessSuffix: String,
    val standbyProcessSuffix: String? = null,
)

data class CoreHostFeatureConfig(
    val tsubasaHostEnabled: Boolean = true,
    /** Plan Section 7: disabled by default in initial APK until independently verified. */
    val tuicDynamicHostEnabled: Boolean = false,
    /** Plan Section 7: disabled by default in initial APK until independently verified. */
    val trustTunnelDynamicHostEnabled: Boolean = false,
    /** "Пока без OTA": core module background fetching defaults OFF until release approval. */
    val remoteCoreUpdatesEnabled: Boolean = false,
    val channel: String = DEFAULT_CHANNEL,
    val stabilityPromotionMs: Long = DEFAULT_STABILITY_PROMOTION_MS,
    val lowRamMemoryClassThresholdMb: Int = DEFAULT_LOW_RAM_THRESHOLD_MB,
    val idleSlotTimeoutMs: Long = DEFAULT_IDLE_SLOT_TIMEOUT_MS,
) {
    fun adapterFor(moduleId: CoreModuleId): CoreModuleAdapterDescriptor = when (moduleId) {
        CoreModuleId.TSUBASA -> CoreModuleAdapterDescriptor(
            moduleId = CoreModuleId.TSUBASA,
            enabledByFeatureFlag = tsubasaHostEnabled,
            defaultBuiltInGenerations = setOf(TsubasaCoreConfig.DEFAULT_GENERATION),
            defaultBuiltInCapabilities = setOf("streams", "datagrams"),
            primaryProcessSuffix = ":core_tsubasa",
            standbyProcessSuffix = ":core_tsubasa_standby",
        )
        CoreModuleId.TUIC -> CoreModuleAdapterDescriptor(
            moduleId = CoreModuleId.TUIC,
            enabledByFeatureFlag = tuicDynamicHostEnabled,
            defaultBuiltInGenerations = setOf("tuic-v5"),
            defaultBuiltInCapabilities = setOf("streams", "datagrams"),
            primaryProcessSuffix = ":core_tuic",
        )
        CoreModuleId.TRUSTTUNNEL -> CoreModuleAdapterDescriptor(
            moduleId = CoreModuleId.TRUSTTUNNEL,
            enabledByFeatureFlag = trustTunnelDynamicHostEnabled,
            defaultBuiltInGenerations = setOf("tt-h2", "tt-h3"),
            defaultBuiltInCapabilities = setOf("streams", "datagrams"),
            primaryProcessSuffix = ":core_trusttunnel",
        )
    }

    fun allAdapters(): List<CoreModuleAdapterDescriptor> = CoreModuleId.entries.map(::adapterFor)

    companion object {
        const val DEFAULT_CHANNEL = "stable"
        const val DEFAULT_STABILITY_PROMOTION_MS = 60_000L
        const val DEFAULT_LOW_RAM_THRESHOLD_MB = 192
        const val DEFAULT_IDLE_SLOT_TIMEOUT_MS = 45_000L
    }
}
