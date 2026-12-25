package com.leviknet.vpn.ui

import com.leviknet.vpn.vpn.PreparedTunnelProfile
import com.leviknet.vpn.vpn.TunnelServer
import com.leviknet.vpn.vpn.VpnConnectionState

/** Only changes to the visible servers restart a round, never traffic counters or ping results. */
internal data class ServerPingRequest(
    val profile: PreparedTunnelProfile,
    val tab: AppTab,
    val connected: Boolean,
    val displayedId: String?,
) {
    fun targets(known: Map<String, Long?>): List<TunnelServer> = profile.servers
        .filter { it.id !in known && (tab == AppTab.SERVERS || it.id == displayedId) }
        .sortedByDescending { it.id == displayedId }
}

internal fun serverPingRequest(visible: Boolean, state: AppUiState): ServerPingRequest? {
    if (!visible || state.refreshing || state.tab != AppTab.HOME && state.tab != AppTab.SERVERS) return null
    val profile = state.profile ?: return null
    val connected = when (state.vpn.state) {
        VpnConnectionState.CONNECTED -> true
        VpnConnectionState.DISCONNECTED, VpnConnectionState.ERROR -> false
        else -> return null
    }
    val displayedId = if (state.automaticServer && !connected) null else displayedServerId(state)
    return ServerPingRequest(profile, state.tab, connected, displayedId)
}
