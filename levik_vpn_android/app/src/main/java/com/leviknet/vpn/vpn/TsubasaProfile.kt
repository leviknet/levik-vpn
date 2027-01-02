package com.leviknet.vpn.vpn

import com.leviknet.vpn.core.telemetry.TsubasaModule
import com.leviknet.vpn.core.telemetry.CoreUpdateObservation
import com.leviknet.vpn.core.telemetry.TurboDiagnostics
import com.leviknet.vpn.core.telemetry.TsubasaTelemetry
import com.leviknet.vpn.core.telemetry.TsubasaTelemetryStage
import java.net.InetAddress
import java.time.Instant
import java.util.Base64
import java.util.Locale
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

@Serializable
enum class TsubasaProfileState {
    @SerialName("ready")
    READY,

    @SerialName("pending")
    PENDING,

    @SerialName("unavailable")
    UNAVAILABLE,

    @SerialName("revoked")
    REVOKED,
}

@Serializable
enum class TsubasaEndpointRole {
    @SerialName("primary")
    PRIMARY,

    @SerialName("reserve")
    RESERVE,
}

@Serializable
data class TsubasaEndpoint(
    val assignmentId: String,
    val role: TsubasaEndpointRole,
    val host: String,
    val ports: List<Int>,
    val generation: String,
    val requiredCapabilities: List<String> = emptyList(),
    val credentialId: String,
    val secret: String,
    val expiresAt: String,
    val presetId: String,
) {
    override fun toString(): String =
        "TsubasaEndpoint(assignmentId=$assignmentId, role=$role, generation=$generation, ports=${ports.size}, presetId=$presetId)"
}

@Serializable
data class TsubasaLocation(
    val locationId: String,
    val countryCode: String,
    val displayName: String,
    val sourceHost: String,
    val sourcePort: Int,
    val endpoints: List<TsubasaEndpoint>,
)

@Serializable
data class TsubasaProfileBlock(
    val schema: Int = 1,
    val state: TsubasaProfileState,
    val revision: Long,
    val validUntil: String? = null,
    val deviceId: String,
    val locations: List<TsubasaLocation> = emptyList(),
)

/**
 * Runtime configuration attached to a prepared [TunnelEngineKind.LEVIK_TSUBASA] server.
 * Secrets stay inside encrypted local caches and are redacted from [toString].
 */
@Serializable
data class TsubasaServerConfig(
    val locationId: String,
    val sourceHost: String,
    val sourcePort: Int,
    val revision: Long,
    val validUntil: String,
    val endpoints: List<TsubasaEndpoint>,
    /** Paired assignmentId -> verified module SHA-256 for rollback/overlap hygiene. */
    val verifiedPairings: Map<String, String> = emptyMap(),
) {
    override fun toString(): String =
        "TsubasaServerConfig(locationId=$locationId, revision=$revision, endpoints=${endpoints.size})"
}

/** Snapshot exposed by the Direct core adapter to populate connection telemetry safely. */
data class TsubasaSessionTelemetry(
    val moduleVer: String,
    val abi: String,
    val hostApi: Int,
    val generation: String,
    val presetId: String?,
    val usedFallback: Boolean,
    val fallbackCode: String?,
    val fecOverheadPct: Int? = null,
    val lossPct: Int? = null,
    val rttMs: Int? = null,
    val candidateTrial: Boolean = false,
    val module: TsubasaModule? = null,
    val update: CoreUpdateObservation? = null,
    val turbo: TurboDiagnostics? = null,
    val runMarker: Any? = null,
) {
    fun toTelemetry(stage: TsubasaTelemetryStage): TsubasaTelemetry = TsubasaTelemetry(
        moduleVer = moduleVer,
        runMarker = runMarker,
        module = module,
        update = update,
        turbo = turbo,
        abi = abi,
        hostApi = hostApi,
        generation = generation,
        presetId = presetId,
        stage = stage,
        stages = buildSet {
            // A trial can only start after the candidate was stored and passed the isolated probe.
            if (candidateTrial) {
                add(TsubasaTelemetryStage.DOWNLOADED)
                add(TsubasaTelemetryStage.PROBED)
            }
            if (module != null || stage == TsubasaTelemetryStage.ROLLED_BACK) add(TsubasaTelemetryStage.STARTED)
        },
        fallback = usedFallback.takeIf { it },
        fallbackCode = fallbackCode?.takeIf { usedFallback || stage == TsubasaTelemetryStage.FAILED || stage == TsubasaTelemetryStage.ROLLED_BACK },
        fecOverheadPct = fecOverheadPct,
        lossPct = lossPct,
        rttMs = rttMs,
    )
}

/**
 * Main-source-set bridge to the Direct-only `com.leviknet.vpn.corehost.CoreHostClient`,
 * keeping Google Play files completely untouched while letting shared Direct code
 * query capabilities, forward catalog revision hints, and commit overlap pairs.
 */
interface TsubasaHostBridge {
    fun isEnabled(): Boolean
    fun hasRunnableModule(): Boolean
    fun workingGenerations(): Set<String>
    fun fallbackGenerations(): Set<String>
    fun advertisedGenerations(): List<String>
    fun stagedCandidateGenerations(): Set<String>
    fun activeModuleSha256(): String?
    fun stagedCandidateSha256(): String?
    fun isModuleHashDenied(sha256: String): Boolean = false
    fun supportsEndpoint(generation: String, requiredCapabilities: Set<String>): Boolean
    fun setOptionalCoreModules(tuic: Boolean, trustTunnel: Boolean) = Unit
    fun setRemoteCoreUpdatesEnabled(enabled: Boolean)
    fun notifyCatalogRevisionHint(moduleId: String, revision: Long?)
    fun setOnEndpointVerified(callback: (assignmentId: String, moduleSha256: String) -> Unit) = Unit
}

/**
 * Parses and validates the optional `tsubasa` block of encrypted Mobile Profile v1.
 * Any schema, limit, or binding error isolates ONLY the `tsubasa` block so base
 * servers and cached profiles are never lost.
 */
object TsubasaProfileParser {
    const val SCHEMA_VERSION = 1
    const val MAX_BLOCK_BYTES = 32_768
    const val MAX_DEPTH = 5
    const val MAX_LOCATIONS = 32
    const val MAX_ENDPOINTS_PER_LOCATION = 4
    const val MAX_TOTAL_ENDPOINTS = 64
    const val MAX_PORTS_PER_ENDPOINT = 8
    const val MAX_CAPABILITIES_PER_ENDPOINT = 8

    private val ROOT_KEYS = setOf("schema", "state", "revision", "validUntil", "deviceId", "locations")
    private val LOCATION_KEYS = setOf("locationId", "countryCode", "displayName", "sourceHost", "sourcePort", "endpoints")
    private val ENDPOINT_KEYS = setOf(
        "assignmentId", "role", "host", "ports", "generation",
        "requiredCapabilities", "credentialId", "secret", "expiresAt", "presetId",
    )
    private val LOCATION_ID = Regex("^[a-z0-9][a-z0-9_-]{0,47}$")
    private val TOKEN = Regex("^[a-z0-9][a-z0-9._-]{0,31}$")
    private val ASSIGNMENT_ID = Regex("^[A-Za-z0-9._:-]{1,128}$")
    private val CREDENTIAL_ID = Regex("^[A-Za-z0-9._:-]{1,64}$")
    private val COUNTRY_CODE = Regex("^[A-Z]{2}$")
    private val DEVICE_ID = Regex("^[0-9a-f]{64}$")
    private val BASE64URL_32_BYTES = Regex("^[A-Za-z0-9_-]{43}$")
    private const val MAX_HOST_LENGTH = 253
    private const val MAX_DISPLAY_NAME_LENGTH = 80
    private const val PSK_RAW_BYTES = 32
    private const val MAX_VALIDITY_SECONDS = 31L * 24 * 60 * 60

    sealed interface ParseOutcome {
        data object Absent : ParseOutcome
        data class Valid(val block: TsubasaProfileBlock) : ParseOutcome
        data class Malformed(val reason: String) : ParseOutcome
    }

    fun parseIsolated(
        element: JsonElement?,
        expectedDeviceId: String?,
        issuedAt: Instant,
        subscriptionExpiresAt: Instant?,
        now: Instant,
    ): ParseOutcome {
        if (element == null || element is JsonNull) return ParseOutcome.Absent
        return try {
            val serializedBytes = element.toString().toByteArray(Charsets.UTF_8).size
            require(serializedBytes <= MAX_BLOCK_BYTES) { "tsubasa_too_large" }
            require(jsonDepth(element) <= MAX_DEPTH) { "tsubasa_too_deep" }
            val root = element as? JsonObject ?: throw IllegalArgumentException("tsubasa_not_object")
            require(root.keys.all { it in ROOT_KEYS }) { "tsubasa_unknown_field" }

            val schema = root.strictInt("schema") ?: throw IllegalArgumentException("tsubasa_invalid_schema")
            require(schema == SCHEMA_VERSION) { "tsubasa_unsupported_schema" }

            val state = when (root.strictString("state")) {
                "ready" -> TsubasaProfileState.READY
                "pending" -> TsubasaProfileState.PENDING
                "unavailable" -> TsubasaProfileState.UNAVAILABLE
                "revoked" -> TsubasaProfileState.REVOKED
                else -> throw IllegalArgumentException("tsubasa_invalid_state")
            }

            val revision = root.strictLong("revision") ?: throw IllegalArgumentException("tsubasa_invalid_revision")
            require(revision >= 0L) { "tsubasa_negative_revision" }

            val deviceId = root.strictString("deviceId") ?: throw IllegalArgumentException("tsubasa_missing_device")
            require(DEVICE_ID.matches(deviceId)) { "tsubasa_invalid_device" }
            if (expectedDeviceId != null) {
                require(deviceId == expectedDeviceId) { "tsubasa_device_mismatch" }
            }

            val rawValidUntil = root["validUntil"]
            val validUntil = when (rawValidUntil) {
                null, is JsonNull -> null
                is JsonPrimitive -> {
                    require(rawValidUntil.isString) { "tsubasa_invalid_valid_until" }
                    parseInstant(rawValidUntil.content, "tsubasa_invalid_valid_until")
                }
                else -> throw IllegalArgumentException("tsubasa_invalid_valid_until")
            }
            if (state == TsubasaProfileState.READY) {
                val expiry = requireNotNull(validUntil) { "tsubasa_missing_valid_until" }
                require(expiry.isAfter(issuedAt) && expiry.isAfter(now)) { "tsubasa_expired" }
                require(!expiry.isAfter(issuedAt.plusSeconds(MAX_VALIDITY_SECONDS))) { "tsubasa_validity_too_long" }
            } else if (validUntil != null) {
                require(!validUntil.isAfter(issuedAt.plusSeconds(MAX_VALIDITY_SECONDS))) { "tsubasa_validity_too_long" }
            }

            val rawLocations = root["locations"] as? JsonArray ?: throw IllegalArgumentException("tsubasa_missing_locations")
            if (state == TsubasaProfileState.READY) {
                require(rawLocations.size in 1..MAX_LOCATIONS) { "tsubasa_invalid_location_count" }
            } else {
                require(rawLocations.isEmpty()) { "tsubasa_unexpected_locations" }
            }

            val seenLocationIds = mutableSetOf<String>()
            val seenAssignmentIds = mutableSetOf<String>()
            var totalEndpoints = 0
            val locations = rawLocations.map { item ->
                val loc = item as? JsonObject ?: throw IllegalArgumentException("tsubasa_invalid_location")
                require(loc.keys == LOCATION_KEYS) { "tsubasa_location_keys" }

                val locationId = loc.strictString("locationId") ?: throw IllegalArgumentException("tsubasa_invalid_location_id")
                require(LOCATION_ID.matches(locationId) && seenLocationIds.add(locationId)) { "tsubasa_duplicate_location_id" }

                val countryCode = loc.strictString("countryCode") ?: throw IllegalArgumentException("tsubasa_invalid_country")
                require(COUNTRY_CODE.matches(countryCode)) { "tsubasa_invalid_country" }

                val displayName = loc.strictString("displayName")?.trim() ?: throw IllegalArgumentException("tsubasa_invalid_name")
                require(displayName.length in 1..MAX_DISPLAY_NAME_LENGTH && displayName.none(Char::isISOControl)) {
                    "tsubasa_invalid_name"
                }

                val sourceHost = loc.strictString("sourceHost")?.trim()?.lowercase(Locale.ROOT)
                    ?: throw IllegalArgumentException("tsubasa_invalid_source_host")
                require(isValidHost(sourceHost)) { "tsubasa_invalid_source_host" }

                val sourcePort = loc.strictInt("sourcePort") ?: throw IllegalArgumentException("tsubasa_invalid_source_port")
                require(sourcePort in 1..65_535) { "tsubasa_invalid_source_port" }

                val rawEndpoints = loc["endpoints"] as? JsonArray ?: throw IllegalArgumentException("tsubasa_missing_endpoints")
                require(rawEndpoints.size in 1..MAX_ENDPOINTS_PER_LOCATION) { "tsubasa_invalid_endpoint_count" }
                totalEndpoints += rawEndpoints.size
                require(totalEndpoints <= MAX_TOTAL_ENDPOINTS) { "tsubasa_too_many_endpoints" }

                val endpoints = rawEndpoints.map { epElement ->
                    parseEndpoint(epElement, seenAssignmentIds, issuedAt, subscriptionExpiresAt, now)
                }

                TsubasaLocation(
                    locationId = locationId,
                    countryCode = countryCode,
                    displayName = displayName,
                    sourceHost = sourceHost,
                    sourcePort = sourcePort,
                    endpoints = endpoints,
                )
            }

            val cappedValidUntil = validUntil?.let { expiry ->
                if (subscriptionExpiresAt != null && expiry.isAfter(subscriptionExpiresAt)) {
                    subscriptionExpiresAt.toString()
                } else {
                    expiry.toString()
                }
            }

            ParseOutcome.Valid(
                TsubasaProfileBlock(
                    schema = schema,
                    state = state,
                    revision = revision,
                    validUntil = cappedValidUntil,
                    deviceId = deviceId,
                    locations = locations,
                ),
            )
        } catch (error: IllegalArgumentException) {
            ParseOutcome.Malformed(error.message ?: "tsubasa_malformed")
        } catch (_: Exception) {
            ParseOutcome.Malformed("tsubasa_malformed")
        }
    }

    private fun parseEndpoint(
        element: JsonElement,
        seenAssignmentIds: MutableSet<String>,
        issuedAt: Instant,
        subscriptionExpiresAt: Instant?,
        now: Instant,
    ): TsubasaEndpoint {
        val obj = element as? JsonObject ?: throw IllegalArgumentException("tsubasa_invalid_endpoint")
        require(obj.keys == ENDPOINT_KEYS) { "tsubasa_endpoint_keys" }

        val assignmentId = obj.strictString("assignmentId") ?: throw IllegalArgumentException("tsubasa_invalid_assignment_id")
        require(ASSIGNMENT_ID.matches(assignmentId) && seenAssignmentIds.add(assignmentId)) {
            "tsubasa_duplicate_assignment_id"
        }

        val role = when (obj.strictString("role")) {
            "primary" -> TsubasaEndpointRole.PRIMARY
            "reserve" -> TsubasaEndpointRole.RESERVE
            else -> throw IllegalArgumentException("tsubasa_invalid_role")
        }

        val host = obj.strictString("host")?.trim()?.lowercase(Locale.ROOT)
            ?: throw IllegalArgumentException("tsubasa_invalid_host")
        require(isValidHost(host)) { "tsubasa_invalid_host" }

        val rawPorts = obj["ports"] as? JsonArray ?: throw IllegalArgumentException("tsubasa_invalid_ports")
        require(rawPorts.size in 1..MAX_PORTS_PER_ENDPOINT) { "tsubasa_invalid_ports" }
        val ports = rawPorts.map { item ->
            val primitive = item as? JsonPrimitive ?: throw IllegalArgumentException("tsubasa_invalid_port")
            require(!primitive.isString) { "tsubasa_invalid_port" }
            val port = primitive.intOrNull ?: throw IllegalArgumentException("tsubasa_invalid_port")
            require(port in 1..65_535) { "tsubasa_invalid_port" }
            port
        }
        require(ports.distinct().size == ports.size) { "tsubasa_duplicate_ports" }

        val generation = obj.strictString("generation") ?: throw IllegalArgumentException("tsubasa_invalid_generation")
        require(TOKEN.matches(generation)) { "tsubasa_invalid_generation" }

        val rawCaps = obj["requiredCapabilities"] as? JsonArray ?: throw IllegalArgumentException("tsubasa_invalid_capabilities")
        require(rawCaps.size <= MAX_CAPABILITIES_PER_ENDPOINT) { "tsubasa_too_many_capabilities" }
        val requiredCapabilities = rawCaps.map { item ->
            val primitive = item as? JsonPrimitive ?: throw IllegalArgumentException("tsubasa_invalid_capability")
            require(primitive.isString && TOKEN.matches(primitive.content)) { "tsubasa_invalid_capability" }
            primitive.content
        }
        require(requiredCapabilities.distinct().size == requiredCapabilities.size) { "tsubasa_duplicate_capabilities" }

        val credentialId = obj.strictString("credentialId") ?: throw IllegalArgumentException("tsubasa_invalid_credential_id")
        require(CREDENTIAL_ID.matches(credentialId)) { "tsubasa_invalid_credential_id" }

        val secret = obj.strictString("secret") ?: throw IllegalArgumentException("tsubasa_invalid_secret")
        require(isValidPskBase64Url(secret)) { "tsubasa_invalid_secret" }

        val expiresAtRaw = obj.strictString("expiresAt") ?: throw IllegalArgumentException("tsubasa_invalid_expires_at")
        val expiresAt = parseInstant(expiresAtRaw, "tsubasa_invalid_expires_at")
        require(expiresAt.isAfter(issuedAt) && expiresAt.isAfter(now)) { "tsubasa_endpoint_expired" }
        require(!expiresAt.isAfter(issuedAt.plusSeconds(MAX_VALIDITY_SECONDS))) { "tsubasa_endpoint_validity_too_long" }
        val cappedExpiresAt = if (subscriptionExpiresAt != null && expiresAt.isAfter(subscriptionExpiresAt)) {
            subscriptionExpiresAt.toString()
        } else {
            expiresAt.toString()
        }

        val presetId = obj.strictString("presetId") ?: throw IllegalArgumentException("tsubasa_invalid_preset")
        require(TOKEN.matches(presetId)) { "tsubasa_invalid_preset" }

        return TsubasaEndpoint(
            assignmentId = assignmentId,
            role = role,
            host = host,
            ports = ports,
            generation = generation,
            requiredCapabilities = requiredCapabilities,
            credentialId = credentialId,
            secret = secret,
            expiresAt = cappedExpiresAt,
            presetId = presetId,
        )
    }

    internal fun isValidPskBase64Url(value: String): Boolean {
        if (!BASE64URL_32_BYTES.matches(value)) return false
        val decoded = runCatching { Base64.getUrlDecoder().decode(value) }.getOrNull() ?: return false
        return try {
            decoded.size == PSK_RAW_BYTES
        } finally {
            decoded.fill(0)
        }
    }

    /** Counts nested JSON containers beneath [element] (`tsubasa -> locations -> loc -> endpoints -> ep -> ports` = 5). */
    internal fun jsonDepth(element: JsonElement): Int = when (element) {
        is JsonObject -> element.values.maxOfOrNull { child ->
            if (child is JsonObject || child is JsonArray) 1 + jsonDepth(child) else 0
        } ?: 0
        is JsonArray -> element.maxOfOrNull { child ->
            if (child is JsonObject || child is JsonArray) 1 + jsonDepth(child) else 0
        } ?: 0
        else -> 0
    }

    private fun parseInstant(value: String, code: String): Instant =
        runCatching { Instant.parse(value) }.getOrElse { throw IllegalArgumentException(code) }

    private fun JsonObject.strictString(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.takeIf(JsonPrimitive::isString)?.content
    }

    private fun JsonObject.strictInt(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.takeUnless(JsonPrimitive::isString)?.intOrNull
    }

    private fun JsonObject.strictLong(key: String): Long? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.takeUnless(JsonPrimitive::isString)?.longOrNull
    }

    private fun isValidHost(value: String): Boolean {
        if (value.length !in 1..MAX_HOST_LENGTH) return false
        if (value.any { it.isISOControl() || it.isWhitespace() } || "://" in value || '/' in value) return false
        return isValidIpv4(value) || isValidIpv6(value) || isValidDnsName(value)
    }

    private fun isValidIpv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) && part.toIntOrNull() in 0..255
        }
    }

    private fun isValidIpv6(value: String): Boolean {
        if (!value.contains(':') || value.length > 45 || value.contains(":::")) return false
        if (!value.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.' }) return false
        return runCatching { InetAddress.getByName(value).hostAddress?.contains(':') == true }.getOrDefault(false)
    }

    private fun isValidDnsName(value: String): Boolean {
        if (value.length !in 1..MAX_HOST_LENGTH || value.endsWith('.')) return false
        val labels = value.split('.')
        return labels.all { label ->
            label.length in 1..63 &&
                label.first().isAsciiAlnum() &&
                label.last().isAsciiAlnum() &&
                label.all { it.isAsciiAlnum() || it == '-' }
        }
    }

    private fun Char.isAsciiAlnum(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
}

/**
 * Rate-limits automatic Tsubasa assignment revision refreshes with jitter and exponential backoff
 * so background sync stays far below Air's 30 requests / 10 minutes profile limit.
 */
class TsubasaRevisionSyncThrottler(
    private val minIntervalMs: Long = MIN_INTERVAL_MS,
    private val windowMs: Long = WINDOW_MS,
    private val maxRequestsPerWindow: Int = MAX_AUTO_REQUESTS_PER_WINDOW,
    private val baseBackoffMs: Long = BASE_BACKOFF_MS,
    private val maxBackoffMs: Long = MAX_BACKOFF_MS,
    private val minJitterMs: Long = MIN_JITTER_MS,
    private val maxJitterMs: Long = MAX_JITTER_MS,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val jitterFraction: () -> Double = Math::random,
) {
    private val lock = Any()
    private val requestTimestamps = ArrayDeque<Long>()
    private var lastAttemptMs = 0L
    private var consecutiveFailures = 0
    private var backoffUntilMs = 0L

    /** Returns delay in ms before next automatic refresh is allowed, or null if window budget is exhausted. */
    fun nextDelayMs(): Long? = synchronized(lock) {
        val now = nowMs()
        prune(now)
        if (requestTimestamps.size >= maxRequestsPerWindow) {
            val oldest = requestTimestamps.first()
            return@synchronized (oldest + windowMs - now).coerceAtLeast(minIntervalMs)
        }
        val minWait = if (lastAttemptMs == 0L) 0L else (lastAttemptMs + minIntervalMs - now).coerceAtLeast(0L)
        val backoffWait = (backoffUntilMs - now).coerceAtLeast(0L)
        val jitter = minJitterMs + ((maxJitterMs - minJitterMs) * jitterFraction().coerceIn(0.0, 1.0)).toLong()
        maxOf(minWait, backoffWait) + jitter
    }

    /** Records that a refresh attempt is starting now. Returns false if budget would be violated. */
    fun tryAcquire(): Boolean = synchronized(lock) {
        val now = nowMs()
        prune(now)
        if (requestTimestamps.size >= maxRequestsPerWindow) return@synchronized false
        if (now < backoffUntilMs) return@synchronized false
        if (lastAttemptMs != 0L && now - lastAttemptMs < minIntervalMs) return@synchronized false
        lastAttemptMs = now
        requestTimestamps.addLast(now)
        true
    }

    fun recordSuccess() = synchronized(lock) {
        consecutiveFailures = 0
        backoffUntilMs = 0L
    }

    fun recordFailure() = synchronized(lock) {
        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(8)
        val multiplier = 1L shl (consecutiveFailures - 1).coerceAtMost(5)
        val delay = (baseBackoffMs * multiplier).coerceAtMost(maxBackoffMs)
        backoffUntilMs = nowMs() + delay
    }

    fun reset() = synchronized(lock) {
        requestTimestamps.clear()
        lastAttemptMs = 0L
        consecutiveFailures = 0
        backoffUntilMs = 0L
    }

    private fun prune(now: Long) {
        while (requestTimestamps.isNotEmpty() && now - requestTimestamps.first() >= windowMs) {
            requestTimestamps.removeFirst()
        }
    }

    companion object {
        const val MIN_INTERVAL_MS = 60_000L
        const val WINDOW_MS = 10 * 60_000L
        // Keep well below Air's 30 req / 10 min profile budget so manual refreshes always have headroom.
        const val MAX_AUTO_REQUESTS_PER_WINDOW = 6
        const val BASE_BACKOFF_MS = 30_000L
        const val MAX_BACKOFF_MS = 10 * 60_000L
        const val MIN_JITTER_MS = 2_000L
        const val MAX_JITTER_MS = 15_000L
    }
}

internal val TSUBASA_SUPPORTED_PRESETS = setOf(
    "balanced-v1",
    "lossy-v1",
    "low-overhead-v1",
    "quic-look-v1",
)

internal fun tsubasaServerId(locationId: String): String = "tsubasa:$locationId"
internal fun tsubasaServerTag(locationId: String): String = "levik-tsubasa-$locationId"
