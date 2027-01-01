package com.leviknet.vpn.vpn

import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.serialization.json.Json

/** In-memory digest only: credentials and settings never become a log or persisted cache key. */
internal object SmartRouteCacheContext {
    fun fingerprint(
        server: TunnelServer,
        settings: List<String>,
        fragmentSniHosts: Set<String> = emptySet(),
        manualFragmentation: Boolean = false,
    ): String {
        val parts = listOf(
            server.engine.name,
            server.outbound.toString(),
            server.tuicConfig?.let { Json.encodeToString(TuicServerConfig.serializer(), it) }.orEmpty(),
            server.tsubasaConfig?.let { Json.encodeToString(TsubasaServerConfig.serializer(), it) }.orEmpty(),
        ) + settings
        val managed = !manualFragmentation && fragmentSniHosts.isNotEmpty() && server.engine == TunnelEngineKind.XRAY &&
            XrayTransportSni.shouldFragment(RealityRepair.repair(server.outbound), fragmentSniHosts)
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in if (managed) parts + "managed-tls-fragment" else parts) {
            val bytes = part.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
