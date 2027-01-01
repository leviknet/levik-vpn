package com.leviknet.vpn.vpn

import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal class TuicTunnelEngineAdapter(
    executablePath: String,
    xrayRuntime: XrayRuntime,
    module: ((Boolean) -> SocksModuleStarter?)? = null,
) : TunnelEngineAdapter by LoopbackSocksTunnelEngineAdapter(
    kind = TunnelEngineKind.LEVIK_TUIC,
    protocol = "tuic",
    xrayRuntime = xrayRuntime,
    createSession = { request, environment ->
        require(request is TunnelEngineRequest.Tuic)
        tuicSession(executablePath, request.config, environment, module?.invoke(false))
    },
    createProbe = { server, environment ->
        // SmartAutoLive carries active user traffic over prepared route-probe TUIC sidecars too,
        // so both session and probe sidecars use the same 2m server-aligned QUIC idle timeout,
        // 25s zero-connection idle close, and wake channel for instant post-sleep recovery.
        server.tuicConfig?.let { tuicSession(executablePath, it, environment) }
    },
)

private fun tuicSession(
    path: String,
    config: TuicServerConfig,
    environment: TunnelEngineEnvironment,
    starter: SocksModuleStarter? = null,
): NativeSocksSession =
    AndroidSocksNativeSession(path, "tuic", environment, supportsWakeChannel = true, moduleStarter = starter) {
        configureTuicOutbound(config)
    }

internal fun kotlinx.serialization.json.JsonObjectBuilder.configureTuicOutbound(
    config: TuicServerConfig,
) {
    put("server", config.address)
    put("server_port", config.port)
    put("uuid", config.uuid)
    put("password", config.password)
    put("congestion_control", config.congestionControl)
    put("udp_relay_mode", config.udpRelayMode)
    put("heartbeat", "10s")
    put("idle_timeout", "2m")
    put("idle_close", "25s")
    putJsonObject("tls") {
        put("enabled", true)
        put("server_name", config.serverName)
        putJsonArray("alpn") { config.alpn.forEach { add(it) } }
        putJsonArray("certificate") { add(config.caCertificatePem) }
    }
}
