package com.leviknet.vpn.vpn

import android.content.Context
import com.leviknet.vpn.corehost.CoreHostClient
import com.leviknet.vpn.corehost.CoreHostRuntime
import com.leviknet.vpn.corehost.CoreModuleId
import com.leviknet.vpn.corehost.CoreSessionRequest
import java.util.UUID
import kotlinx.coroutines.CancellationException

internal fun createTunnelEngineRegistry(
    xrayRuntime: XrayRuntime,
    nativeLibraryDir: String,
    appContext: Context? = null,
): TunnelEngineRegistry {
    val coreHostClient = appContext?.let { ctx ->
        runCatching { CoreHostRuntime.get(ctx) }.getOrNull()
    }
    return TunnelEngineRegistry(
        listOf(
            XrayTunnelEngineAdapter(xrayRuntime),
            RelayTunnelEngineAdapter(
                AndroidRelayNativeSessionFactory(
                    java.io.File(nativeLibraryDir, "liblevikrelay.so").absolutePath,
                    AndroidRelayVkTurnProvider(appContext?.applicationContext),
                ),
                xrayRuntime,
            ),
            YandexTunnelEngineAdapter(
                AndroidYandexNativeSessionFactory(
                    java.io.File(nativeLibraryDir, "liblevikyandex.so").absolutePath,
                ),
                xrayRuntime,
            ),
            TuicTunnelEngineAdapter(
                java.io.File(nativeLibraryDir, "libleviktuic.so").absolutePath,
                xrayRuntime,
                module = { coreHostClient?.socksModule(CoreModuleId.TUIC, "tuic-v5") },
            ),
            TrustTunnelEngineAdapter(
                java.io.File(nativeLibraryDir, "libleviktrusttunnel.so").absolutePath,
                xrayRuntime,
                module = { quic -> coreHostClient?.socksModule(CoreModuleId.TRUSTTUNNEL, if (quic) "tt-h3" else "tt-h2") },
            ),
            TsubasaTunnelEngineAdapter(coreHostClient, xrayRuntime),
            GameTunnelEngineAdapter(
                AndroidGameNativeSessionFactory(
                    java.io.File(nativeLibraryDir, "liblevikgame.so").absolutePath,
                ),
                xrayRuntime,
            ),
        ),
    )
}

// Only live sessions may take a module slot. Smart Auto probes keep their independent helpers.
internal fun CoreHostClient.socksModule(id: CoreModuleId, generation: String): SocksModuleStarter? {
    val capabilities = setOf("streams", "datagrams")
    if (!supportsEndpoint(id, generation, capabilities)) return null
    return SocksModuleStarter { config, environment ->
        try {
            val handle = startSession(CoreSessionRequest(
                moduleId = id,
                attemptId = UUID.randomUUID().toString(),
                configJson = config,
                serverGeneration = generation,
                requiredCapabilities = capabilities,
                protectAndBind = { environment.protector.protectAndBind(it) },
                onTerminalFailure = { environment.terminalFailureHandler("${id.wireId}_process_exited") },
            ))
            object : SocksModuleSession {
                override val endpoint = handle.proxyEndpoint
                override fun verified() = handle.reportPathVerified()
                override fun stop(failureCode: String?) = handle.stop(failureCode == null, failureCode)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // The caller starts the bundled helper with the same validated profile.
        }
    }
}
