package com.leviknet.vpn.vpn

/** A network change cannot expand the user's ordinary-service routing authority. */
internal fun networkHandoverCandidates(
    servers: List<TunnelServer>,
    policy: ServiceRouteProfile?,
    tsubasaAutoEnabled: Boolean = false,
): List<TunnelServer> =
    servers.filter { server ->
        server.isSmartAutoCandidate(tsubasaAutoEnabled && (policy == null || policy.rules.isEmpty())) && (policy == null ||
            ((policy.rules.isEmpty() || server.engine == TunnelEngineKind.XRAY) && policy.exitFor(server)?.let {
                it.state == "enabled" && !it.exitId.startsWith("personal:")
            } == true))
    }
