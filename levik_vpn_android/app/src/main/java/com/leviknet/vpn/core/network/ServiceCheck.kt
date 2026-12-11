package com.leviknet.vpn.core.network

import com.leviknet.vpn.core.platform.SharedSite
import com.leviknet.vpn.vpn.ServiceRouteProfile
import com.leviknet.vpn.vpn.ServiceRouteRule
import com.leviknet.vpn.vpn.publicExternalAddress
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request

internal enum class ServiceResult { ANSWERED, REFUSED, NO_RESPONSE, UNKNOWN }

internal fun canSendDiagnosticsStats(optedInAtStart: Boolean, stillAllowed: () -> Boolean): Boolean =
    optedInAtStart && stillAllowed()

internal fun serviceResult(code: Int?): ServiceResult = when (code) {
    null -> ServiceResult.NO_RESPONSE
    in 200..399 -> ServiceResult.ANSWERED
    in 400..599 -> ServiceResult.REFUSED
    else -> ServiceResult.UNKNOWN
}

internal fun serviceRouteId(id: String) = if (id == "chatgpt") "openai" else id

internal fun diagnosticHost(input: String): String? {
    val raw = input.trim()
    if (raw.length !in 4..253 || raw.any { it.isWhitespace() || it in "/:#@?[]" }) return null
    val normalized = SharedSite.normalize(raw) ?: return null
    val host = if (raw.startsWith("www.", ignoreCase = true)) "www.$normalized" else normalized
    return host.takeIf {
        it.length <= 253 && it.substringAfterLast('.') !in setOf(
            "local", "localhost", "localdomain", "internal", "lan", "home", "invalid", "test", "example", "onion", "arpa",
        )
    }
}

/** Match the client-side rule only. A configured target is not a receipt for the active exit. */
internal fun ServiceRouteProfile.ruleForDiagnostic(host: String): ServiceRouteRule? =
    rules.takeWhile { rule -> rule.domains.none { it.startsWith("regexp:") } }.firstOrNull { rule ->
        rule.domains.any { domain ->
            val suffix = domain.removePrefix("domain:").removePrefix("full:")
            host == suffix || domain.startsWith("domain:") && host.endsWith(".$suffix")
        }
    }

/** Local, user-initiated test. Neither the host nor the HTTP error goes into a report. */
internal object WebsiteCheck {
    private class NonPublicHost : UnknownHostException()

    private val client by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addresses = Dns.SYSTEM.lookup(hostname)
                    if (addresses.isEmpty() || addresses.any { !publicExternalAddress(it.hostAddress.orEmpty()) }) throw NonPublicHost()
                    return addresses
                }
            })
            .callTimeout(5, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    suspend fun run(host: String): ServiceResult = withContext(Dispatchers.IO) {
        val name = diagnosticHost(host) ?: return@withContext ServiceResult.UNKNOWN
        try {
            val request = Request.Builder().url("https://$name/").header("Cache-Control", "no-store").build()
            client.newCall(request).execute().use { serviceResult(it.code) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: NonPublicHost) {
            ServiceResult.UNKNOWN
        } catch (_: java.io.IOException) {
            ServiceResult.NO_RESPONSE
        } catch (_: IllegalArgumentException) {
            ServiceResult.UNKNOWN
        }
    }
}
