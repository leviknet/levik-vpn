package com.leviknet.vpn.core.network

import com.leviknet.vpn.vpn.ServiceRouteState
import com.leviknet.vpn.vpn.ServiceRouteTarget
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.add

/** Only this fixed catalogue can be sent by the repair flow. Unknown and typed hosts stay local. */
@Serializable
internal enum class RepairSite(val checkId: String, val label: String, val domain: String, val checkHost: String = domain) {
    YOUTUBE("youtube", "YouTube", "youtube.com", "www.youtube.com"),
    TELEGRAM("telegram", "Telegram", "t.me"),
    INSTAGRAM("instagram", "Instagram", "instagram.com", "www.instagram.com"),
    DISCORD("discord", "Discord", "discord.com"),
    CHATGPT("chatgpt", "ChatGPT", "chatgpt.com");

    val serviceId get() = serviceRouteId(checkId)
    companion object {
        fun from(id: String?) = entries.singleOrNull { it.checkId == id }
    }
}

@Serializable internal data class RepairSubject(val kind: String, val id: String? = null, val value: String? = null, val match: String? = null)
@Serializable internal data class RepairScope(val kind: String, val deviceIds: List<String> = emptyList())
@Serializable internal data class RepairRule(
    val id: String, val subject: RepairSubject, val scope: RepairScope,
    val route: ServiceRouteTarget, val fallback: ServiceRouteTarget, val includeSu: Boolean = false,
)
@Serializable internal data class RepairDevice(
    val id: String, val current: Boolean, val platform: String, val state: String,
    val desiredRevision: Long, val appliedRevision: Long?, val routes: List<ServiceRouteState> = emptyList(),
)
@Serializable internal data class RepairExit(val exitId: String, val role: String, val state: String, val countryCode: String)
@Serializable internal data class RepairCatalogItem(val id: String, val domains: List<String>)
@Serializable internal data class RepairSnapshot(
    val ok: Boolean, val revision: Long, val registryAvailable: Boolean,
    val devices: List<RepairDevice>, val rules: List<RepairRule>,
    val exits: List<RepairExit>, val catalog: List<RepairCatalogItem>,
) {
    fun own(id: String) = devices.singleOrNull { it.current }?.takeIf {
        ok && revision >= 0 && it.id == id && it.platform == "android" && it.desiredRevision == revision
    }

    private fun overrides(site: RepairSite, device: String) = rules.filter {
        it.subject.kind == "service" && it.subject.id == site.serviceId &&
            it.scope.kind == "devices" && device in it.scope.deviceIds
    }

    fun plan(site: RepairSite, owner: String, device: String, countries: Set<String>): SiteRepair? {
        val phone = own(device) ?: return null
        if (!registryAvailable || phone.state != "applied" || phone.appliedRevision != revision ||
            catalog.none { it.id == site.serviceId && site.domain in it.domains }) return null
        // Never install a lower-priority service rule behind an explicit website exception.
        if (rules.any { rule ->
            val sub = rule.subject
            val domain = sub.value ?: return@any false
            sub.kind == "domain" && (rule.scope.kind == "all" || device in rule.scope.deviceIds) &&
                (site.checkHost == domain || sub.match != "exact" && site.checkHost.endsWith(".$domain"))
        }) return null
        val matching = overrides(site, device)
        if (matching.size > 1) return null
        val previous = matching.singleOrNull()
        val enabled = exits.filter { it.role == "ordinary" && it.state == "enabled" }
        if (previous != null) {
            previous.route.validate(false)
            previous.fallback.validate(true)
            if (previous.scope.deviceIds.size != 1 || previous.includeSu || listOf(previous.route, previous.fallback).any { value ->
                value.countryCode?.let { country -> enabled.none { it.countryCode == country } } == true ||
                    value.exitId?.let { id -> enabled.none { it.exitId == id } } == true
            }) return null
        }
        val country = enabled.map { it.countryCode }.firstOrNull {
            it in countries && it != previous?.route?.countryCode && it.matches(Regex("[A-Z]{2}"))
        } ?: return null
        return SiteRepair(owner, device, site, country, revision, previous?.route, previous?.fallback)
    }

    fun matches(attempt: SiteRepair): RepairRule? {
        if (own(attempt.device) == null) return null
        return overrides(attempt.site, attempt.device).singleOrNull()?.takeIf {
            it.scope.deviceIds == listOf(attempt.device) && it.id == (attempt.ruleId ?: it.id) &&
                runCatching { UUID.fromString(it.id).toString() == it.id }.getOrDefault(false) &&
                it.route == ServiceRouteTarget("country", attempt.country) && it.fallback == ServiceRouteTarget("block") && !it.includeSu
        }
    }

    fun confirm(attempt: SiteRepair): SiteRepair? {
        if (revision != attempt.revision + 1) return null
        val rule = matches(attempt) ?: return null
        return attempt.copy(ruleId = rule.id)
    }

    fun ready(attempt: SiteRepair): Boolean {
        val phone = own(attempt.device) ?: return false
        if (attempt.ruleId == null || matches(attempt) == null || phone.state != "applied" || phone.appliedRevision != revision) return false
        val path = phone.routes.singleOrNull { it.id == attempt.ruleId } ?: return false
        return path.state == "active" && exits.any {
            it.exitId == path.exitId && it.role == "ordinary" && it.state == "enabled" && it.countryCode == attempt.country
        }
    }

    fun restored(attempt: SiteRepair): Boolean {
        if (own(attempt.device) == null) return false
        val items = overrides(attempt.site, attempt.device)
        if (attempt.previous == null) return items.isEmpty()
        return items.singleOrNull()?.let { it.route == attempt.previous && it.fallback == attempt.previousFallback } == true
    }
}

/** Encrypted undo record. Only the previous per-device values, never the whole account or other device IDs. */
@Serializable
internal data class SiteRepair(
    val owner: String, val device: String, val site: RepairSite, val country: String, val revision: Long,
    val previous: ServiceRouteTarget?, val previousFallback: ServiceRouteTarget?,
    val key: String = UUID.randomUUID().toString(), val ruleId: String? = null,
) {
    fun applyBody() = mutation(revision, key, ServiceRouteTarget("country", country), ServiceRouteTarget("block"))

    fun undoBody(fresh: RepairSnapshot): JsonObject? {
        if (ruleId == null || fresh.revision <= revision || fresh.matches(this) == null) return null
        val undoKey = UUID.nameUUIDFromBytes("restore:$key:${fresh.revision}".encodeToByteArray()).toString()
        return mutation(fresh.revision, undoKey, previous, previousFallback)
    }

    private fun mutation(expected: Long, operation: String, route: ServiceRouteTarget?, fallback: ServiceRouteTarget?): JsonObject {
        require(device.length in 16..160 && expected >= 0 && (route == null) == (fallback == null))
        val subject = buildJsonObject { put("kind", "service"); put("id", site.serviceId) }
        return buildJsonObject {
            put("expectedRevision", expected)
            put("idempotencyKey", operation)
            if (route == null) {
                put("op", "reset")
                put("subject", subject)
                putJsonArray("deviceIds") { add(device) }
            } else {
                route.validate(false)
                requireNotNull(fallback).validate(true)
                put("op", "upsert")
                putJsonObject("rule") {
                    put("subject", subject)
                    putJsonObject("scope") { put("kind", "devices"); putJsonArray("deviceIds") { add(device) } }
                    put("route", route.body())
                    put("fallback", fallback.body())
                    put("includeSu", false)
                }
            }
        }
    }

    private fun ServiceRouteTarget.body() = buildJsonObject {
        put("kind", this@body.kind)
        countryCode?.let { put("countryCode", it) }
        exitId?.let { put("exitId", it) }
    }
}
