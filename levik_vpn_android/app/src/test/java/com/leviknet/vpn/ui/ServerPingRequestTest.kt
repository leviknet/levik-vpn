package com.leviknet.vpn.ui

import com.leviknet.vpn.vpn.PreparedTunnelProfile
import com.leviknet.vpn.vpn.TunnelServer
import com.leviknet.vpn.vpn.VpnConnectionState
import com.leviknet.vpn.vpn.VpnSnapshot
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerPingRequestTest {
    private val servers = listOf("saved", "other", "active").map { id ->
        TunnelServer(id, id, id, "DE", JsonObject(emptyMap()))
    }
    private val home = AppUiState(
        profile = PreparedTunnelProfile(1, "profile", "subscription", "", servers = servers),
        selectedServerId = "saved",
        vpn = VpnSnapshot(state = VpnConnectionState.CONNECTED, serverId = "active"),
    )

    @Test
    fun `home renews only the displayed endpoint when its route or cached ping expires`() {
        val request = requireNotNull(serverPingRequest(true, home))
        assertEquals(listOf(servers.last()), request.targets(emptyMap()))
        assertEquals(emptyList<TunnelServer>(), request.targets(mapOf("active" to 24L)))
        assertEquals(emptyList<TunnelServer>(), request.targets(mapOf("active" to null)))
        assertEquals(request, serverPingRequest(true, home.copy(serverPings = mapOf("active" to 24L), pingingServers = true)))
        assertNotEquals(request, serverPingRequest(true, home.copy(vpn = home.vpn.copy(serverId = "other"))))
        assertEquals(emptyList<TunnelServer>(), serverPingRequest(true, home.copy(vpn = home.vpn.copy(mainSelectionCertain = false)))?.targets(emptyMap()))
    }

    @Test
    fun `entering the list immediately requests missing entries even while connected`() {
        val list = home.copy(tab = AppTab.SERVERS)
        val request = requireNotNull(serverPingRequest(true, list))
        assertNotEquals(serverPingRequest(true, home), request)
        assertEquals(listOf("active", "other"), request.targets(mapOf("saved" to 42L)).map { it.id })
        assertEquals(servers.size, serverPingRequest(true, list.copy(vpn = VpnSnapshot()))?.targets(emptyMap())?.size)
    }

    @Test
    fun `a loaded profile and a visible manual choice start a round without waiting for the timer`() {
        val manual = home.copy(automaticServer = false, vpn = VpnSnapshot())
        assertEquals(listOf(servers.first()), serverPingRequest(true, manual)?.targets(emptyMap()))
        assertEquals(emptyList<TunnelServer>(), serverPingRequest(true, manual.copy(automaticServer = true))?.targets(emptyMap()))
        assertNull(serverPingRequest(true, manual.copy(profile = null)))
        assertNull(serverPingRequest(true, manual.copy(refreshing = true)))
        assertNull(serverPingRequest(true, manual.copy(tab = AppTab.STATS)))
        assertNull(serverPingRequest(true, manual.copy(vpn = VpnSnapshot(state = VpnConnectionState.CONNECTING))))
        assertNull(serverPingRequest(false, manual))
    }
}
