package com.leviknet.vpn.vpn

import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal class TrustTunnelEngineAdapter(
    executablePath: String,
    xrayRuntime: XrayRuntime,
    module: ((Boolean) -> SocksModuleStarter?)? = null,
    validate: (String, LocalProxyEndpoint) -> Unit = { _, _ -> },
) : TunnelEngineAdapter by LoopbackSocksTunnelEngineAdapter(
    kind = TunnelEngineKind.LEVIK_TRUSTTUNNEL,
    protocol = "trusttunnel",
    xrayRuntime = xrayRuntime,
    createSession = { request, environment ->
        require(request is TunnelEngineRequest.TrustTunnel)
        trustTunnelSession(executablePath, request.config, environment, module?.invoke(request.config.quic))
    },
    createProbe = { server, environment ->
        server.trustTunnelConfig?.let { trustTunnelSession(executablePath, it, environment) }
    },
    validate = validate,
)

private fun trustTunnelSession(
    path: String,
    config: TrustTunnelServerConfig,
    environment: TunnelEngineEnvironment,
    starter: SocksModuleStarter? = null,
): NativeSocksSession =
    AndroidSocksNativeSession(path, "trusttunnel", environment, moduleStarter = starter) {
        configureTrustTunnelOutbound(config)
    }

internal fun kotlinx.serialization.json.JsonObjectBuilder.configureTrustTunnelOutbound(
    config: TrustTunnelServerConfig,
) {
    put("server", config.address)
    put("server_port", config.port)
    put("username", config.username)
    put("password", config.password)
    put("quic", config.quic)
    // Probe the TrustTunnel endpoint directly via CONNECT _check after >30s silence (never on
    // a timer) so post-sleep NAT expiry rebuilds quickly without slow origins tearing down a
    // healthy session; idle_timeout stays >30s to clean up 0-stream idle sessions cleanly.
    put("health_check", true)
    put("idle_timeout", if (config.quic) "45s" else "2m")
    putJsonObject("tls") {
        put("enabled", true)
        put("server_name", config.serverName)
        if (!config.quic) putJsonObject("utls") {
            put("enabled", true)
            put("fingerprint", "chrome")
        }
    }
}
