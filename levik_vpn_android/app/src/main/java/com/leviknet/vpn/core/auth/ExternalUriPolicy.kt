package com.leviknet.vpn.core.auth

import com.leviknet.vpn.core.network.ServiceEndpoints
import java.net.URI
import java.util.Locale

internal object ExternalUriPolicy {
    private const val TELEGRAM_HOST = "t.me"
    private const val TELEGRAM_PROXY_PREFIX = "tg://proxy?"
    private const val LEGACY_FREE_PROXY_SERVER = "mt.leviknet.com"
    private const val FREE_PROXY_SERVER = "mt.leviknet.org"
    private val PROXY_SERVER = Regex("[A-Za-z0-9.-]{1,253}")
    private val PROXY_SECRET = Regex("[A-Za-z0-9_-]{8,512}")

    fun isAllowedHttpsHost(host: String): Boolean {
        val normalizedHost = host.lowercase(Locale.ROOT)
        return normalizedHost == TELEGRAM_HOST ||
            ServiceEndpoints.websiteHosts().any { normalizedHost == it || normalizedHost.endsWith(".$it") }
    }

    // Payment effects are emitted only from authenticated mobile API responses.
    // The server pins the provider origin; Android still rejects unsafe URL syntax.
    fun isAllowedPaymentUrl(rawUrl: String): Boolean = runCatching {
        val uri = URI(rawUrl)
        uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrBlank() &&
            uri.userInfo == null &&
            uri.port in setOf(-1, 443) &&
            uri.fragment == null
    }.getOrDefault(false)

    fun canonicalFreeProxyUrl(rawUrl: String): String? {
        if (!rawUrl.startsWith(TELEGRAM_PROXY_PREFIX) || rawUrl.length > 2_048) return null
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
        if (uri.rawFragment != null) return null
        val parts = uri.rawQuery?.split('&') ?: return null
        val fields = parts.associate { it.substringBefore('=') to it.substringAfter('=', "") }
        if (parts.size != 3 || fields.keys != setOf("server", "port", "secret")) return null
        val server = fields.getValue("server")
        val port = fields.getValue("port").toIntOrNull()
        if (!PROXY_SERVER.matches(server) ||
            port == null || port !in 1..65_535 || !PROXY_SECRET.matches(fields.getValue("secret"))
        ) return null
        if (!server.equals(LEGACY_FREE_PROXY_SERVER, ignoreCase = true)) return rawUrl
        return TELEGRAM_PROXY_PREFIX + parts.joinToString("&") { part ->
            if (part.startsWith("server=")) "server=$FREE_PROXY_SERVER" else part
        }
    }
}
