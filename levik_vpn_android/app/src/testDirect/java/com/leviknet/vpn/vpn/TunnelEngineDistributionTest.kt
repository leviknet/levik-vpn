package com.leviknet.vpn.vpn

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelEngineDistributionTest {
    @Test
    fun `direct distribution announces xray and relay profile engines`() {
        val registry = createTunnelEngineRegistry(
            xrayRuntime = XrayRuntime(Json),
            nativeLibraryDir = "/data/app/lib",
        )

        assertEquals(
            setOf(
                TunnelEngineKind.XRAY, TunnelEngineKind.LEVIK_RELAY, TunnelEngineKind.LEVIK_YANDEX, TunnelEngineKind.LEVIK_TUIC,
                TunnelEngineKind.LEVIK_GAME, TunnelEngineKind.LEVIK_TRUSTTUNNEL, TunnelEngineKind.LEVIK_TSUBASA,
            ),
            registry.supportedProfileEngines,
        )
        assertTrue(
            "Direct must use the real native relay adapter",
            registry.require(TunnelEngineKind.LEVIK_RELAY) is RelayTunnelEngineAdapter,
        )
        assertTrue(
            Class.forName("com.leviknet.vpn.vpn.RelayTunnelEngineAdapter") != null,
        )
        assertTrue(
            "Direct must use the native TUIC sidecar adapter",
            registry.require(TunnelEngineKind.LEVIK_TUIC) is TuicTunnelEngineAdapter,
        )
        assertTrue(
            "Direct must use the native Tsubasa CoreHost adapter",
            registry.require(TunnelEngineKind.LEVIK_TSUBASA) is TsubasaTunnelEngineAdapter,
        )
        assertTrue(
            "Direct must use the native Game sidecar adapter",
            registry.require(TunnelEngineKind.LEVIK_GAME) is GameTunnelEngineAdapter,
        )
    }

    @Test
    fun `tuic outbound config aligns idle_timeout with server while keeping idle_close`() {
        val outbound = buildJsonObject {
            configureTuicOutbound(
                TuicServerConfig(
                    address = "198.51.100.20",
                    port = 8443,
                    uuid = "11111111-1111-1111-1111-111111111111",
                    password = "secret",
                    serverName = "tuic.example.net",
                    alpn = listOf("h3"),
                    congestionControl = "bbr",
                    udpRelayMode = "native",
                    caCertificatePem = "-----BEGIN CERTIFICATE-----\nTEST\n-----END CERTIFICATE-----",
                ),
            )
        }
        assertEquals("10s", outbound["heartbeat"]?.jsonPrimitive?.contentOrNull)
        assertEquals("2m", outbound["idle_timeout"]?.jsonPrimitive?.contentOrNull)
        assertEquals("25s", outbound["idle_close"]?.jsonPrimitive?.contentOrNull)
    }
}
