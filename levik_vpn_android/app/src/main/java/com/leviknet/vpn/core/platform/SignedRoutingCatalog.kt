package com.leviknet.vpn.core.platform

import com.leviknet.vpn.core.network.ServiceEndpoints
import com.leviknet.vpn.data.adBlockDomain
import java.net.InetAddress
import java.security.PublicKey
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal data class SignedRoutingCatalog(
    val sequence: Long,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val russianCidrs: List<String>,
    val lteIpv4: List<String>,
    val lteDomains: List<String>,
) {
    fun usableAt(now: Instant): Boolean = expiresAt > now && issuedAt <= now.plusSeconds(600)
}

internal object SignedRoutingCatalogPolicy {
    const val FILE_NAME = "levik-routing-v1.json"
    const val MAX_BYTES = 2 * 1024 * 1024
    private const val KEY_ID = "levik-config-p256-v1"
    private val lifetime = Duration.ofDays(180)
    private val ipv6Literal = Regex("^[0-9a-f:]{2,39}$")
    private val ipv4Octet = Regex("^(0|[1-9][0-9]{0,2})$")

    fun verify(body: ByteArray, signature: String, key: PublicKey? = null): SignedRoutingCatalog? {
        if (body.size > MAX_BYTES || !ServiceEndpoints.signatureValid(body, signature, key)) return null
        return runCatching {
            val root = Json.parseToJsonElement(body.decodeToString()) as? JsonObject ?: return null
            if ((root["schema"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull != 1 || root.text("keyId") != KEY_ID) return null
            val sequence = (root["sequence"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 } ?: return null
            val issuedAt = Instant.parse(root.text("issuedAt") ?: return null)
            val expiresAt = Instant.parse(root.text("expiresAt") ?: return null)
            if (expiresAt <= issuedAt || Duration.between(issuedAt, expiresAt) > lifetime) return null
            val ru4 = list(root, "ruIpv4", 1_000..35_000, ::publicIpv4) ?: return null
            val ru6 = list(root, "ruIpv6", 100..12_000, ::publicIpv6) ?: return null
            val lte4 = list(root, "lteIpv4", 25_000..65_000, ::publicIpv4) ?: return null
            val lteDomains = list(root, "lteDomains", 700..5_000) { adBlockDomain(it) == it } ?: return null
            SignedRoutingCatalog(sequence, issuedAt, expiresAt, ru4 + ru6, lte4, lteDomains.map { "domain:$it" })
        }.getOrNull()
    }

    private fun list(root: JsonObject, name: String, count: IntRange, valid: (String) -> Boolean): List<String>? {
        val raw = root[name] as? JsonArray ?: return null
        if (raw.size !in count) return null
        val result = raw.map { value ->
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (!valid(text)) return null
            text
        }
        return result.takeIf { it.toSet().size == raw.size }
    }

    internal fun publicIpv4(cidr: String): Boolean {
        val address = cidr.substringBefore('/').split('.')
        val prefix = prefix(cidr, 1..32) ?: return false
        if (address.size != 4 || !address.all(ipv4Octet::matches)) return false
        var start = 0L
        for (octet in address) {
            val n = octet.toInt()
            if (n > 255) return false
            start = (start shl 8) or n.toLong()
        }
        val mask = (1L shl (32 - prefix)) - 1
        return start and mask == 0L && reservedV4.none { (first, last) -> start <= last && first <= start + mask }
    }

    internal fun publicIpv6(cidr: String): Boolean {
        val host = cidr.substringBefore('/')
        val prefix = prefix(cidr, 3..128) ?: return false
        if (!ipv6Literal.matches(host) || ':' !in host) return false
        val address = runCatching { InetAddress.getByName(host).address }.getOrNull() ?: return false
        if (address.size != 16 || (address.first().toInt() and 0xe0) != 0x20) return false
        for (index in address.indices) {
            val bits = (prefix - index * 8).coerceIn(0, 8)
            if (address[index].toInt() and ((1 shl (8 - bits)) - 1) != 0) return false
        }
        return reservedV6.none { (reserved, bits) ->
            val common = minOf(prefix, bits)
            (0 until (common + 7) / 8).all { index ->
                val checked = (common - index * 8).coerceIn(0, 8)
                val mask = 0xff shl (8 - checked)
                (address[index].toInt() xor reserved[index].toInt()) and mask == 0
            }
        }
    }

    private fun prefix(cidr: String, allowed: IntRange): Int? {
        val value = cidr.substringAfter('/', "")
        return value.toIntOrNull()?.takeIf { it in allowed && it.toString() == value }
    }

    private val reservedV4 = listOf(
        0x00000000L to 0x00ffffffL, 0x0a000000L to 0x0affffffL, 0x64400000L to 0x647fffffL,
        0x7f000000L to 0x7fffffffL, 0xa9fe0000L to 0xa9feffffL, 0xac100000L to 0xac1fffffL,
        0xc0000000L to 0xc00000ffL, 0xc0000200L to 0xc00002ffL, 0xc0586300L to 0xc05863ffL,
        0xc0a80000L to 0xc0a8ffffL, 0xc6120000L to 0xc613ffffL, 0xc6336400L to 0xc63364ffL,
        0xcb007100L to 0xcb0071ffL, 0xe0000000L to 0xffffffffL,
    )

    private val reservedV6 = listOf("2001::" to 23, "2001:db8::" to 32, "2002::" to 16, "3fff::" to 20)
        .map { (host, prefix) -> InetAddress.getByName(host).address to prefix }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
