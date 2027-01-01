package com.leviknet.vpn.core.platform

import com.leviknet.vpn.core.auth.ExternalUriPolicy
import com.leviknet.vpn.core.telemetry.TelemetryProtocol
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Anonymous app configuration from the website, docs/app-platform.md:
 * switches, announcements and the protocols that work best on the current
 * operator. Requests carry only the platform and version.
 */

enum class AnnouncementLevel(val wire: String) {
    INFO("info"),
    WARNING("warning"),
    CRITICAL("critical"),
}

data class AppAnnouncement(
    val id: String,
    val level: AnnouncementLevel,
    val title: String,
    val body: String,
    /** Only Levik website or Telegram links; others are dropped. */
    val linkUrl: String?,
    val notify: Boolean,
    val startsAtMs: Long,
    val endsAtMs: Long,
)

data class RemoteFlag(val enabled: Boolean, val rolloutPercent: Int)

data class ProtocolAdvice(val preferred: List<String>, val avoid: List<String>)

data class DisabledProtocols(val global: Set<String> = emptySet(), val operator: Set<String> = emptySet())

data class TransportSniPolicy(
    val fragmentSniHosts: Set<String> = emptySet(),
    val preferredSniHosts: Set<String> = emptySet(),
)

data class RemoteConfig(
    val flags: Map<String, RemoteFlag>,
    val announcements: List<AppAnnouncement>,
    val protocols: ProtocolAdvice?,
    val refreshAfterSeconds: Long,
    /** Hosts whose XHTTP outbound needs Mux.Cool; the server decides, the app keeps no host list. */
    val xhttpMuxHosts: Set<String> = emptySet(),
    /** Planned work on servers within the next day, by node id. */
    val maintenance: List<MaintenanceWindow> = emptyList(),
    /** How busy each server is, 0 (idle) to 1 (full), by node id. */
    val nodeLoad: Map<String, Double> = emptyMap(),
    val disabledProtocols: DisabledProtocols = DisabledProtocols(),
    val transportSni: TransportSniPolicy = TransportSniPolicy(),
    /** Optional per-module core catalog revision hints from `/api/app/v1/config`. */
    val coreCatalogRevisions: Map<String, Long> = emptyMap(),
)

data class StoredRemoteConfig(
    /** The server response as received; parsed again on load. */
    val response: JsonElement,
    val config: RemoteConfig,
    val fetchedAtMs: Long,
    /** Advice measured on the physical network; through the tunnel the server sees a Levik node. */
    val advice: ProtocolAdvice?,
    val adviceAtMs: Long?,
)

object RemoteConfigPolicy {
    /** Advice describes the operator at the time; an old one may be about another network. */
    const val PROTOCOL_ADVICE_TTL_MS = 6 * 60 * 60 * 1_000L
    const val TRANSPORT_SNI_TTL_MS = 6 * 60 * 60 * 1_000L
    const val OPERATOR_PROTOCOL_RESTRICTIONS_TTL_MS = 15 * 60 * 1_000L
    private const val GLOBAL_PROTOCOL_RESTRICTIONS_TTL_MS = 24 * 60 * 60 * 1_000L
    const val FLAG_TSUBASA_SMART_AUTO = "tsubasa_smart_auto"
    const val FLAG_TUIC_CORE_MODULE = "tuic_core_module"
    const val FLAG_TRUSTTUNNEL_CORE_MODULE = "trusttunnel_core_module"
    const val FLAG_TSUBASA_CORE_UPDATES = "tsubasa_core_updates"

    /** Load changes by the minute; an older answer no longer tells free servers from busy ones. */
    const val NODE_LOAD_TTL_MS = 10 * 60 * 1_000L
    private const val MAX_NODE_LOAD = 200
    private val NODE_ID = Regex("^n1[0-9a-f]{20}$")
    private const val MIN_REFRESH_S = 5 * 60L
    private const val MAX_REFRESH_S = 24 * 60 * 60L
    private const val DEFAULT_REFRESH_S = 15 * 60L
    private const val MAX_ANNOUNCEMENTS = 20
    private const val MAX_ADVICE = 16
    private val PROTOCOL = Regex("^[a-z0-9-]{1,24}$")
    private val SUPPORTED_PROTOCOLS = TelemetryProtocol.entries.map { it.wire }.toSet()
    private val FLAG_KEY = Regex("^[a-z][a-z0-9_]{1,47}$")
    private val ANNOUNCEMENT_ID = Regex("^[0-9a-f-]{36}$")
    private const val MAX_HOSTS = 32
    private const val MAX_CORE_CATALOG_REVISIONS = 16
    private val MODULE_ID = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")
    private val HOSTNAME = Regex("^(?=.{1,253}$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$")

    fun parse(value: JsonElement): RemoteConfig? {
        val root = value as? JsonObject ?: return null
        if (root.bool("ok") != true) return null
        val refresh = (root["refreshAfterSeconds"] as? JsonPrimitive)?.doubleOrNull
            ?.takeIf { it.isFinite() }
            ?.let { Math.round(it).coerceIn(MIN_REFRESH_S, MAX_REFRESH_S) }
            ?: DEFAULT_REFRESH_S
        val flags = (root["flags"] as? JsonObject).orEmpty().mapNotNull { (key, raw) ->
            val flag = raw as? JsonObject ?: return@mapNotNull null
            val enabled = flag.bool("enabled")
            if (!FLAG_KEY.matches(key) || enabled == null) return@mapNotNull null
            val percent = (flag["rolloutPercent"] as? JsonPrimitive)?.doubleOrNull
                ?.takeIf { it.isFinite() }?.let { Math.round(it).toInt() } ?: 100
            key to RemoteFlag(enabled, percent.coerceIn(0, 100))
        }.toMap()
        val announcements = (root["announcements"] as? JsonArray).orEmpty()
            .take(MAX_ANNOUNCEMENTS)
            .mapNotNull(::parseAnnouncement)
        val transport = root["transport"] as? JsonObject
        return RemoteConfig(
            flags = flags,
            announcements = announcements,
            protocols = parseAdvice(root["protocols"]),
            refreshAfterSeconds = refresh,
            xhttpMuxHosts = parseHosts(transport?.get("xhttpMuxHosts")),
            maintenance = ServerMaintenance.parse(root["maintenance"]),
            nodeLoad = parseNodeLoad(root["nodeLoad"]),
            disabledProtocols = parseDisabledProtocols(root["disabled_protocols"]),
            transportSni = TransportSniPolicy(
                fragmentSniHosts = parseSniHosts(transport?.get("fragmentSniHosts")),
                preferredSniHosts = parseSniHosts(transport?.get("preferredSniHosts")),
            ),
            coreCatalogRevisions = parseCoreCatalogRevisions(root["coreCatalogRevisions"]),
        )
    }

    private fun parseCoreCatalogRevisions(value: JsonElement?): Map<String, Long> {
        val obj = value as? JsonObject ?: return emptyMap()
        return obj.entries.asSequence()
            .mapNotNull { (moduleId, raw) ->
                val revision = (raw as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull
                    ?.takeIf { it >= 0L }
                if (MODULE_ID.matches(moduleId) && revision != null) moduleId to revision else null
            }
            .take(MAX_CORE_CATALOG_REVISIONS)
            .toMap()
    }

    private fun parseDisabledProtocols(value: JsonElement?): DisabledProtocols {
        val policy = value as? JsonObject ?: return DisabledProtocols()
        fun protocols(key: String): Set<String> = (policy[key] as? JsonArray).orEmpty().asSequence()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
            .filter { it in SUPPORTED_PROTOCOLS }
            .take(MAX_ADVICE)
            .toSet()
        return DisabledProtocols(protocols("global"), protocols("operator"))
    }

    fun isProtocolDisabled(
        protocol: String,
        stored: StoredRemoteConfig?,
        operator: Set<String>,
        nowMs: Long,
    ): Boolean = protocol in operator || stored != null &&
        nowMs - stored.fetchedAtMs in 0 until GLOBAL_PROTOCOL_RESTRICTIONS_TTL_MS &&
        protocol in stored.config.disabledProtocols.global

    private fun parseNodeLoad(value: JsonElement?): Map<String, Double> = (value as? JsonObject).orEmpty()
        .asSequence()
        .mapNotNull { (id, raw) ->
            val load = (raw as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.doubleOrNull
                ?.takeIf { it.isFinite() && it in 0.0..1.0 }
            if (NODE_ID.matches(id) && load != null) id to load else null
        }
        .take(MAX_NODE_LOAD)
        .toMap()

    /** Server load while the answer is fresh; empty otherwise. */
    fun currentNodeLoad(stored: StoredRemoteConfig?, nowMs: Long): Map<String, Double> {
        val current = stored ?: return emptyMap()
        return if (nowMs - current.fetchedAtMs < NODE_LOAD_TTL_MS) current.config.nodeLoad else emptyMap()
    }

    private fun parseHosts(value: JsonElement?): Set<String> = (value as? JsonArray).orEmpty()
        .asSequence()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.lowercase() }
        .filter(HOSTNAME::matches)
        .take(MAX_HOSTS)
        .toSet()

    internal fun normalizeSniHost(value: String): String? {
        if (value.length !in 3..253 || value.any { it.code > 127 }) return null
        val host = value.lowercase()
        return host.takeIf { HOSTNAME.matches(it) && it.substringAfterLast('.').any { char -> char in 'a'..'z' } }
    }

    private fun parseSniHosts(value: JsonElement?): Set<String> = (value as? JsonArray).orEmpty()
        .asSequence()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.let(::normalizeSniHost) }
        .distinct()
        .take(MAX_HOSTS)
        .toSet()

    fun currentTransportSni(stored: StoredRemoteConfig?, nowMs: Long): TransportSniPolicy =
        stored?.takeIf { nowMs - it.fetchedAtMs in 0 until TRANSPORT_SNI_TTL_MS }?.config?.transportSni
            ?: TransportSniPolicy()

    private fun parseAnnouncement(value: JsonElement): AppAnnouncement? {
        val item = value as? JsonObject ?: return null
        val id = item.text("id")?.takeIf(ANNOUNCEMENT_ID::matches) ?: return null
        val level = AnnouncementLevel.entries.firstOrNull { it.wire == item.text("level") } ?: return null
        val title = item.text("title")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 80 } ?: return null
        val body = item.text("body")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 600 } ?: return null
        val starts = item.text("startsAt")?.let(::instantMs) ?: return null
        val ends = item.text("endsAt")?.let(::instantMs) ?: return null
        if (ends <= starts) return null
        return AppAnnouncement(
            id = id,
            level = level,
            title = title,
            body = body,
            linkUrl = item.text("linkUrl")?.takeIf(::isAllowedLink),
            notify = item.bool("notify") == true,
            startsAtMs = starts,
            endsAtMs = ends,
        )
    }

    fun parseAdvice(value: JsonElement?): ProtocolAdvice? {
        val advice = value as? JsonObject ?: return null
        val preferred = advice["preferred"] as? JsonArray ?: return null
        val avoid = advice["avoid"] as? JsonArray ?: return null
        fun list(items: JsonArray) = items
            .mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
            .filter(PROTOCOL::matches)
            .take(MAX_ADVICE)
        return ProtocolAdvice(list(preferred), list(avoid))
    }

    /** Announcements to show now, without the ones the user closed. */
    fun visible(config: RemoteConfig?, dismissed: Set<String>, nowMs: Long): List<AppAnnouncement> =
        config?.announcements.orEmpty().filter {
            it.startsAtMs <= nowMs && nowMs < it.endsAtMs && it.id !in dismissed
        }

    /**
     * A gradual rollout: the bucket comes from a random salt that never leaves
     * the phone, so the server cannot tell which installs got a feature.
     */
    fun flagEnabled(config: RemoteConfig?, key: String, salt: String): Boolean {
        val flag = config?.flags?.get(key) ?: return false
        if (!flag.enabled) return false
        if (flag.rolloutPercent >= 100) return true
        val digest = MessageDigest.getInstance("SHA-256").digest("$salt:$key".toByteArray(Charsets.UTF_8))
        val bucket = (((digest[0].toInt() and 0xff) shl 8) or (digest[1].toInt() and 0xff)) % 100
        return bucket < flag.rolloutPercent
    }

    /** Advice is used only while it is fresh. */
    fun currentAdvice(stored: StoredRemoteConfig?, nowMs: Long): ProtocolAdvice? {
        val advice = stored?.advice ?: return null
        val at = stored.adviceAtMs ?: return null
        return advice.takeIf { nowMs - at < PROTOCOL_ADVICE_TTL_MS }
    }

    /** Keeps the previous advice when this response did not come over the physical network or had none. */
    fun merge(
        previous: StoredRemoteConfig?,
        response: JsonElement,
        config: RemoteConfig,
        nowMs: Long,
        direct: Boolean,
    ): StoredRemoteConfig {
        val fresh = direct && config.protocols != null
        return StoredRemoteConfig(
            response = response,
            config = config,
            fetchedAtMs = nowMs,
            advice = if (fresh) config.protocols else previous?.advice,
            adviceAtMs = if (fresh) nowMs else previous?.adviceAtMs,
        )
    }

    /**
     * Narrows the automatic choice: protocols that mostly fail on this operator
     * are skipped, and those that work well are tried first. Latency still picks
     * the server within the narrowed set.
     */
    fun <Server> candidates(
        servers: List<Server>,
        advice: ProtocolAdvice?,
        protocolOf: (Server) -> String,
    ): List<Server> {
        if (advice == null) return servers
        val avoid = advice.avoid.toSet()
        val pool = servers.filter { protocolOf(it) !in avoid }.ifEmpty { servers }
        val preferred = advice.preferred.toSet()
        return pool.filter { protocolOf(it) in preferred }.ifEmpty { pool }
    }

    fun encodeStored(stored: StoredRemoteConfig): JsonObject = buildJsonObject {
        put("response", stored.response)
        put("fetchedAt", stored.fetchedAtMs)
        put("advice", stored.advice?.let { advice ->
            buildJsonObject {
                put("preferred", JsonArray(advice.preferred.map(::JsonPrimitive)))
                put("avoid", JsonArray(advice.avoid.map(::JsonPrimitive)))
            }
        } ?: JsonNull)
        put("adviceAt", stored.adviceAtMs?.let(::JsonPrimitive) ?: JsonNull)
    }

    fun decodeStored(value: JsonElement): StoredRemoteConfig? {
        val root = value as? JsonObject ?: return null
        val response = root["response"] ?: return null
        val config = parse(response) ?: return null
        val fetchedAt = (root["fetchedAt"] as? JsonPrimitive)?.longOrNull ?: return null
        val advice = parseAdvice(root["advice"])
        val adviceAt = (root["adviceAt"] as? JsonPrimitive)?.longOrNull
        return StoredRemoteConfig(response, config, fetchedAt, advice, adviceAt.takeIf { advice != null })
    }

    private fun isAllowedLink(value: String): Boolean {
        if (value.length > 300) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.rawUserInfo == null &&
            uri.host?.let(ExternalUriPolicy::isAllowedHttpsHost) == true
    }

    private fun instantMs(value: String): Long? = runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()

    private fun JsonObject.text(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content

    private fun JsonObject.bool(key: String): Boolean? =
        (get(key) as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull
}
