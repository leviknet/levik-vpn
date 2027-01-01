package com.leviknet.vpn.vpn

import android.content.res.Resources
import com.leviknet.vpn.R
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal fun TunnelServer.localizedName(resources: Resources): String = when {
    engine == TunnelEngineKind.LEVIK_YANDEX -> resources.getString(R.string.yandex_title)
    id == EXTERNAL_AUTO_ID -> resources.getString(R.string.external_pool_title)
    else -> name
}

class TunnelProfilePreparer(
    private val xrayRuntime: XrayRuntime,
    /** True only where the TUIC sidecar is packaged (Direct). */
    private val includeTuic: Boolean = false,
    /** True only where the Game sidecar is packaged (Direct). */
    private val includeGame: Boolean = false,
    private val includeTrustTunnel: Boolean = false,
    private val includeExternalPool: Boolean = false,
    private val includeTsubasa: Boolean = false,
    private val tsubasaEndpointFilter: (TsubasaEndpoint) -> Boolean = { true },
) {
    fun prepare(
        profile: TunnelProfile,
        tsubasaVerifiedPairings: Map<String, String> = emptyMap(),
    ): PreparedTunnelProfile {
        val converted = xrayRuntime.convertProfile(profile)
        val relayServers = profile.bootstrap?.let { bootstrap ->
            prepareRelayServers(bootstrap, profile.routing)
        }.orEmpty()
        val yandexServers = profile.yandexBootstrap?.let { bootstrap ->
            listOf(TunnelServer(
                id = "yandex:document",
                tag = "yandex:document",
                name = "Via Yandex",
                countryCode = "XX",
                outbound = JsonObject(emptyMap()),
                engine = TunnelEngineKind.LEVIK_YANDEX,
                category = TunnelServerCategory.MOBILE_ALLOWLIST,
                yandexConfig = YandexServerConfig(bootstrap, profile.routing),
            ))
        }.orEmpty()
        val telemostServers = profile.telemostBootstrap?.let { bootstrap ->
            listOf(TunnelServer(
                id = "yandex:telemost", tag = "yandex:telemost", name = "Via Yandex", countryCode = "XX",
                outbound = JsonObject(emptyMap()), engine = TunnelEngineKind.LEVIK_YANDEX,
                category = TunnelServerCategory.MOBILE_ALLOWLIST,
                yandexConfig = YandexServerConfig(routing = profile.routing, telemost = bootstrap),
            ))
        }.orEmpty()
        val tuicServers = profile.source
            ?.takeIf { includeTuic }
            ?.let { source -> TuicLinkParser.parse(source.content) }
            .orEmpty()
        // Remnawave's stub links (expired, no ordinary servers on «Только Game»…) are never servers.
        val (placeholders, xrayServers) = converted.servers.partition { it.isSubscriptionPlaceholder() }
        // Game node links never become ordinary servers; Direct makes them one Levik Game server.
        val game = GameProfile.split(xrayServers + tuicServers, profile.game, includeGame)
        val baseServers = game.ordinary + listOfNotNull(game.game) + relayServers + yandexServers + telemostServers
        val availablePairs = (MAX_SERVERS - baseServers.size).coerceAtLeast(0) / 2
        val trustTunnelServers = profile.source?.takeIf { includeTrustTunnel && game.game?.gameConfig?.only != true }
            ?.let { TrustTunnelLinkParser.parse(it.content).take(availablePairs * 2) }.orEmpty()
        val existingServers = baseServers + trustTunnelServers
        val tsubasaServers = prepareTsubasaServers(
            profile = profile,
            ordinaryServers = game.ordinary,
            existingServers = existingServers,
            gameOnly = game.game?.gameConfig?.only == true,
            verifiedPairings = tsubasaVerifiedPairings,
        )
        val externalPool = profile.externalPool?.takeIf { profile.externalPoolAllowed && includeExternalPool && game.game?.gameConfig?.only != true }?.validated()
        val servers = existingServers + tsubasaServers + if (externalPool?.servers?.isNotEmpty() == true) listOf(externalAutoServer()) else emptyList()

        if (servers.isEmpty() && placeholders.isNotEmpty()) {
            throw SubscriptionNoticeException(subscriptionNotice(placeholders.first().name))
        }
        require(servers.isNotEmpty()) { "Tunnel profile has no servers" }
        require(servers.count { it.id != EXTERNAL_AUTO_ID } <= MAX_SERVERS) { "Tunnel profile has too many servers" }
        require(servers.map(TunnelServer::id).distinct().size == servers.size) {
            "Tunnel profile contains duplicate server identifiers"
        }
        require(servers.map(TunnelServer::tag).distinct().size == servers.size) {
            "Tunnel profile contains duplicate server tags"
        }

        return converted.copy(
            relayCredentialExpiresAt = profile.bootstrap?.expiresAt,
            servers = servers,
            gameOnly = game.game?.gameConfig?.only == true,
            externalPool = externalPool,
            externalPoolAllowed = profile.externalPoolAllowed && includeExternalPool && game.game?.gameConfig?.only != true,
            tsubasaRevision = profile.tsubasa?.revision,
            tsubasaValidUntil = profile.tsubasa?.validUntil?.takeIf { tsubasaServers.isNotEmpty() },
        )
    }

    internal fun prepareTsubasaServers(
        profile: TunnelProfile,
        ordinaryServers: List<TunnelServer>,
        existingServers: List<TunnelServer>,
        gameOnly: Boolean,
        verifiedPairings: Map<String, String> = emptyMap(),
    ): List<TunnelServer> {
        if (!includeTsubasa || gameOnly) return emptyList()
        val tsubasa = profile.tsubasa ?: return emptyList()
        if (tsubasa.state != TsubasaProfileState.READY) return emptyList()
        val validUntil = tsubasa.validUntil ?: return emptyList()
        val remainingSlots = (MAX_SERVERS - existingServers.size).coerceAtLeast(0)
        if (remainingSlots == 0) return emptyList()

        val existingIds = existingServers.mapTo(mutableSetOf(), TunnelServer::id)
        val existingTags = existingServers.mapTo(mutableSetOf(), TunnelServer::tag)
        val ordinaryAnchors = ordinaryServers
            .asSequence()
            .filter {
                it.engine == TunnelEngineKind.XRAY &&
                    it.effectiveCategory() == TunnelServerCategory.REGULAR &&
                    !it.isHomeRoadServer()
            }
            .mapNotNull { server ->
                val host = server.syncHost()?.lowercase(Locale.ROOT) ?: return@mapNotNull null
                val port = server.syncPort() ?: return@mapNotNull null
                host to port
            }
            .toSet()

        val result = mutableListOf<TunnelServer>()
        for (location in tsubasa.locations) {
            if (result.size >= remainingSlots) break
            // Keyed strictly to an allowed ordinary source entry (never LTE/Game/Road/hidden).
            val anchorKey = location.sourceHost.lowercase(Locale.ROOT) to location.sourcePort
            if (anchorKey !in ordinaryAnchors) continue

            val compatibleEndpoints = location.endpoints
                .filter { it.presetId in TSUBASA_SUPPORTED_PRESETS && tsubasaEndpointFilter(it) }
                .sortedBy { if (it.role == TsubasaEndpointRole.PRIMARY) 0 else 1 }
            if (compatibleEndpoints.isEmpty()) continue

            val stableId = tsubasaServerId(location.locationId)
            val stableTag = tsubasaServerTag(location.locationId)
            if (!existingIds.add(stableId) || !existingTags.add(stableTag)) continue

            val primary = compatibleEndpoints.first()
            result += TunnelServer(
                id = stableId,
                tag = stableTag,
                name = location.displayName,
                countryCode = location.countryCode.uppercase(Locale.ROOT),
                // Descriptive non-secret metadata only; never handed to Xray directly without withSocksProxy.
                outbound = buildJsonObject {
                    put("tag", stableTag)
                    put("protocol", "tsubasa")
                    putJsonObject("settings") {
                        put("address", primary.host)
                        put("port", primary.ports.first())
                    }
                },
                engine = TunnelEngineKind.LEVIK_TSUBASA,
                category = TunnelServerCategory.REGULAR,
                networkRequirement = TunnelNetworkRequirement.ANY,
                tsubasaConfig = TsubasaServerConfig(
                    locationId = location.locationId,
                    sourceHost = location.sourceHost.lowercase(Locale.ROOT),
                    sourcePort = location.sourcePort,
                    revision = tsubasa.revision,
                    validUntil = validUntil,
                    endpoints = compatibleEndpoints,
                    verifiedPairings = verifiedPairings.filterKeys { id ->
                        compatibleEndpoints.any { it.assignmentId == id }
                    },
                ),
            )
        }
        return result
    }

    internal fun prepareRelayServers(
        bootstrap: RelayBootstrap,
        routing: TunnelRouting?,
    ): List<TunnelServer> = bootstrap.nodes.map { node ->
        val stableId = "relay:${node.id}"
        TunnelServer(
            id = stableId,
            tag = stableId,
            name = node.displayName,
            countryCode = node.countryCode.uppercase(Locale.ROOT),
            outbound = JsonObject(emptyMap()),
            engine = TunnelEngineKind.LEVIK_RELAY,
            category = TunnelServerCategory.MOBILE_ALLOWLIST,
            networkRequirement = TunnelNetworkRequirement.ANY,
            relayConfig = RelayServerConfig(
                bootstrap = bootstrap,
                node = node,
                routing = routing,
            ),
        )
    }

    private companion object {
        const val MAX_SERVERS = 200
    }
}
