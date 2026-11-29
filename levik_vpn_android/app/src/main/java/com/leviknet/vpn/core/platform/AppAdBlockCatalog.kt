package com.leviknet.vpn.core.platform

import com.leviknet.vpn.core.network.ServiceEndpoints
import com.leviknet.vpn.data.adBlockDomain
import java.security.PublicKey
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal data class AppAdBlockCatalog(
    val sequence: Long,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val domains: Set<String>,
) {
    fun usableAt(now: Instant): Boolean = expiresAt > now && issuedAt <= now.plusSeconds(600)
}

internal object AppAdBlockCatalogPolicy {
    const val FILE_NAME = "levik-adblock-v1.json"
    const val MAX_BYTES = 64 * 1024
    private const val MAX_DOMAINS = 2_048
    private const val KEY_ID = "levik-config-p256-v1"
    private val maxValidity = Duration.ofDays(180)

    fun verify(body: ByteArray, signature: String, key: PublicKey? = null): AppAdBlockCatalog? {
        if (body.size > MAX_BYTES || !ServiceEndpoints.signatureValid(body, signature, key)) return null
        return runCatching {
            val root = Json.parseToJsonElement(body.decodeToString()) as? JsonObject ?: return null
            if ((root["schema"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull != 1 || root.text("keyId") != KEY_ID) return null
            val sequence = (root["sequence"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 } ?: return null
            val issuedAt = Instant.parse(root.text("issuedAt") ?: return null)
            val expiresAt = Instant.parse(root.text("expiresAt") ?: return null)
            if (expiresAt <= issuedAt || Duration.between(issuedAt, expiresAt) > maxValidity) return null
            val values = root["domains"] as? JsonArray ?: return null
            if (values.size > MAX_DOMAINS) return null
            val domains = values.map { value ->
                val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                adBlockDomain(raw)?.takeIf { it == raw } ?: return null
            }.toSet()
            if (domains.size != values.size) return null
            AppAdBlockCatalog(sequence, issuedAt, expiresAt, domains)
        }.getOrNull()
    }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
