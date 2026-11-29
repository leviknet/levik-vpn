package com.leviknet.vpn.vpn

import com.leviknet.vpn.core.platform.RemoteConfigPolicy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal object XrayTransportSni {
    private val tcpProtocols = setOf("vless", "vmess", "trojan", "shadowsocks")
    private val tcpTransports = setOf("raw", "tcp", "ws", "httpupgrade", "grpc", "xhttp", "splithttp", "http", "h2")

    fun preferred(server: TunnelServer, hosts: Set<String>): Boolean =
        hosts.isNotEmpty() && server.engine == TunnelEngineKind.XRAY &&
            serverName(RealityRepair.repair(server.outbound)) in hosts

    fun shouldFragment(outbound: JsonObject, hosts: Set<String>): Boolean {
        if (hosts.isEmpty() || serverName(outbound) !in hosts) return false
        val stream = outbound["streamSettings"] as? JsonObject ?: return false
        if (stream.keys.any { it.equals("finalmask", ignoreCase = true) }) return false
        val socket = stream["sockopt"] ?: return true
        return socket is JsonObject && socket.keys.none { it.equals("dialerProxy", ignoreCase = true) }
    }

    private fun serverName(outbound: JsonObject): String? {
        if (outbound.text("protocol")?.lowercase() !in tcpProtocols) return null
        val stream = outbound["streamSettings"] as? JsonObject ?: return null
        if ((stream.text("network") ?: "tcp").lowercase() !in tcpTransports) return null
        val settingsKey = when (stream.text("security")?.lowercase()) {
            "tls" -> "tlsSettings"
            "reality" -> "realitySettings"
            else -> return null
        }
        val settings = stream[settingsKey] as? JsonObject ?: return null
        // XHTTP may negotiate HTTP/3 even though its network field says XHTTP.
        if ((settings["alpn"] as? JsonArray).orEmpty().any {
                (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.lowercase()?.startsWith("h3") == true
            }
        ) return null
        return settings.text("serverName")?.let(RemoteConfigPolicy::normalizeSniHost)
    }

    private fun JsonObject.text(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
}
