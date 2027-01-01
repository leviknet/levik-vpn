package com.leviknet.vpn.vpn

import com.leviknet.vpn.core.network.buildDirectProfileHeaders
import com.leviknet.vpn.core.platform.LiveEvent
import com.leviknet.vpn.core.platform.RemoteConfigPolicy
import com.leviknet.vpn.core.telemetry.AttemptCause
import com.leviknet.vpn.core.telemetry.AttemptStage
import com.leviknet.vpn.core.telemetry.SessionRecorder
import com.leviknet.vpn.core.telemetry.SessionTrigger
import com.leviknet.vpn.core.telemetry.TelemetryClientInfo
import com.leviknet.vpn.core.telemetry.TelemetryProtocol
import com.leviknet.vpn.core.telemetry.TelemetrySessionSettings
import com.leviknet.vpn.core.telemetry.TsubasaTelemetry
import com.leviknet.vpn.core.telemetry.TsubasaTelemetryStage
import com.leviknet.vpn.data.AppRepository
import com.leviknet.vpn.data.AppAdBlockMode
import com.leviknet.vpn.data.AppAdBlockSettings
import com.leviknet.vpn.data.RoutingPreset
import com.leviknet.vpn.data.evaluateTsubasaServiceRouteState
import com.leviknet.vpn.data.recordMandatoryTsubasaServiceRoutePolicy
import com.leviknet.vpn.data.SplitTunnelMode
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TsubasaIntegrationTest {
    private val now = Instant.parse("2027-01-01T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val parser = TunnelProfileParser(json = json, clock = clock)

    private val validPsk = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 7).toByte() })
    private val validPsk2 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 31).toByte() })
    private val deviceId = "a".repeat(64)

    @Test
    fun `old pre-Tsubasa cached PreparedTunnelProfile deserializes cleanly offline after upgrade`() {
        val preTsubasaJson = """
        {
          "version": 1,
          "profileId": "legacy-profile-1",
          "subscriptionId": "sub-1",
          "issuedAt": "2026-12-20T00:00:00Z",
          "subscriptionExpiresAt": "2027-06-01T00:00:00Z",
          "servers": [{
            "id": "vless-de-1",
            "tag": "vless-de-1",
            "name": "Germany 1",
            "countryCode": "DE",
            "outbound": {
              "tag": "vless-de-1",
              "protocol": "vless",
              "settings": {"address": "198.51.100.1", "port": 443}
            },
            "engine": "xray",
            "category": "regular"
          }],
          "directDomains": ["domain:bank.ru"],
          "directApps": ["ru.example.bank"]
        }
        """.trimIndent()

        val restored = json.decodeFromString<PreparedTunnelProfile>(preTsubasaJson)
        assertEquals("legacy-profile-1", restored.profileId)
        assertEquals(1, restored.servers.size)
        assertEquals("vless-de-1", restored.servers.single().id)
        assertNull(restored.servers.single().tsubasaConfig)
        assertNull(restored.tsubasaRevision)
        assertNull(restored.tsubasaValidUntil)
        assertEquals(listOf("domain:bank.ru"), restored.directDomains)
        assertEquals(listOf("ru.example.bank"), restored.directApps)
    }

    @Test
    fun `parses valid optional tsubasa block alongside v1 source`() {
        val raw = baseProfileJson(tsubasaJson = validTsubasaJson())
        val parsed = parser.parse(raw.encodeToByteArray(), "subscription-123", expectedDeviceId = deviceId)

        assertFalse(parsed.tsubasaMalformed)
        assertEquals("vless://example", parsed.source?.content)
        val block = requireNotNull(parsed.tsubasa)
        assertEquals(1, block.schema)
        assertEquals(TsubasaProfileState.READY, block.state)
        assertEquals(42L, block.revision)
        assertEquals(deviceId, block.deviceId)
        assertEquals(1, block.locations.size)
        val loc = block.locations.single()
        assertEquals("de-fra", loc.locationId)
        assertEquals("DE", loc.countryCode)
        assertEquals("de1.example.net", loc.sourceHost)
        assertEquals(443, loc.sourcePort)
        assertEquals(1, loc.endpoints.size)
        assertEquals("gen2", loc.endpoints.single().generation)
        assertEquals("balanced-v1", loc.endpoints.single().presetId)
        // Secret must be redacted from toString()
        assertFalse(loc.endpoints.single().toString().contains(validPsk))
    }

    @Test
    fun `malformed tsubasa block never drops base servers or fails v1 profile parsing`() {
        val malformedVariants = listOf(
            "\"not-an-object\"",
            """{"schema":99,"state":"ready","revision":1,"validUntil":"2027-01-02T00:00:00Z","deviceId":"$deviceId","locations":[]}""",
            """{"schema":1,"state":"bogus","revision":1,"deviceId":"$deviceId","locations":[]}""",
            """{"schema":1,"state":"ready","revision":1,"validUntil":"2027-01-02T00:00:00Z","deviceId":"${"b".repeat(64)}","locations":[]}""",
            """{"schema":1,"state":"pending","revision":1,"deviceId":"$deviceId","locations":[${locationJson()}]}""",
            // Unknown field / TOML / update URL injection
            validTsubasaJson().replace("\"schema\": 1,", "\"schema\": 1, \"updateUrl\": \"https://evil.example/a.so\","),
            // Invalid secret length
            validTsubasaJson(secret = "too-short"),
            // Expired validUntil
            validTsubasaJson(validUntil = "2026-01-01T00:00:00Z"),
            // Oversized > 32768 bytes
            """{"schema":1,"state":"ready","revision":1,"validUntil":"2027-01-02T00:00:00Z","deviceId":"$deviceId","pad":"${"x".repeat(33_000)}","locations":[]}""",
            // Excessive container nesting depth > 5
            """{"schema":1,"a":{"b":{"c":{"d":{"e":{"f":{"g":1}}}}}}}""",
            // Duplicate ports
            validTsubasaJson(ports = "[44301, 44301]"),
            // URL in host
            validTsubasaJson(host = "https://198.51.100.10/x"),
        )

        malformedVariants.forEachIndexed { index, badBlock ->
            val raw = baseProfileJson(tsubasaJson = badBlock)
            val parsed = parser.parse(raw.encodeToByteArray(), "subscription-123", expectedDeviceId = deviceId)
            assertEquals("Base source must survive malformed case #$index", "vless://example", parsed.source?.content)
            assertEquals("Base routing must survive malformed case #$index", listOf("domain:example.org"), parsed.routing?.directDomains)
            assertNull("Malformed tsubasa block #$index must be isolated", parsed.tsubasa)
            assertTrue("Malformed flag must be set for case #$index", parsed.tsubasaMalformed)
        }
    }

    @Test
    fun `accepts explicit pending unavailable and revoked states with nullable validUntil`() {
        for (state in listOf("pending", "unavailable", "revoked")) {
            val raw = baseProfileJson(
                tsubasaJson = """{"schema":1,"state":"$state","revision":15,"validUntil":null,"deviceId":"$deviceId","locations":[]}""",
            )
            val parsed = parser.parse(raw.encodeToByteArray(), "subscription-123", expectedDeviceId = deviceId)
            assertFalse(parsed.tsubasaMalformed)
            assertEquals(state, parsed.tsubasa?.state?.name?.lowercase())
            assertEquals(15L, parsed.tsubasa?.revision)
            assertNull(parsed.tsubasa?.validUntil)
            assertTrue(parsed.tsubasa?.locations.orEmpty().isEmpty())
        }
    }

    @Test
    fun `200-server cap preserves ALL existing non-Tsubasa servers and generates unique stable IDs`() {
        val preparer = TunnelProfilePreparer(
            xrayRuntime = XrayRuntime(json),
            includeTsubasa = true,
            tsubasaEndpointFilter = { it.generation == "gen2" },
        )
        val ordinary199 = (1..199).map { idx ->
            vlessServer(id = "vless-$idx", host = "198.51.100.${(idx % 200) + 1}", port = 1000 + idx)
        }
        val locations = (1..3).map { idx ->
            tsubasaLocation(
                locationId = "loc-$idx",
                sourceHost = "198.51.100.${(idx % 200) + 1}",
                sourcePort = 1000 + idx,
                assignmentId = "asgn-$idx",
            )
        }
        val profile = TunnelProfile(
            version = 1,
            profileId = "p1",
            subscriptionId = "sub-1",
            issuedAt = "2027-01-01T11:59:00Z",
            tsubasa = TsubasaProfileBlock(
                state = TsubasaProfileState.READY,
                revision = 7,
                validUntil = "2027-01-02T12:00:00Z",
                deviceId = deviceId,
                locations = locations,
            ),
        )

        val addedAt199 = preparer.prepareTsubasaServers(profile, ordinary199, ordinary199, gameOnly = false)
        assertEquals(1, addedAt199.size)
        assertEquals("tsubasa:loc-1", addedAt199.single().id)
        assertEquals("levik-tsubasa-loc-1", addedAt199.single().tag)

        val ordinary200 = ordinary199 + vlessServer("vless-200", "198.51.100.205", 1200)
        val addedAt200 = preparer.prepareTsubasaServers(profile, ordinary200, ordinary200, gameOnly = false)
        assertTrue("200 existing servers must be preserved without adding Tsubasa", addedAt200.isEmpty())

        // Stable ID never changes when revision or secret rotates
        val rotated = profile.copy(
            tsubasa = profile.tsubasa!!.copy(
                revision = 99,
                locations = listOf(
                    tsubasaLocation("loc-1", "198.51.100.2", 1001, "asgn-new", secret = validPsk2),
                ),
            ),
        )
        val afterRotation = preparer.prepareTsubasaServers(rotated, ordinary199.take(1), ordinary199.take(1), gameOnly = false)
        assertEquals("tsubasa:loc-1", afterRotation.single().id)
        assertFalse(afterRotation.single().id.contains(validPsk2))
        assertFalse(afterRotation.single().id.contains("99"))
    }

    @Test
    fun `unmatched or mobile or home-road source entries never receive Tsubasa`() {
        val preparer = TunnelProfilePreparer(XrayRuntime(json), includeTsubasa = true)
        val regular = vlessServer("v-reg", "de1.example.net", 443)
        val lte = vlessServer("v-lte", "lte.example.net", 443).copy(category = TunnelServerCategory.MOBILE)
        val homeRoad = vlessServer("v-home", "home.example.net", 443).copy(name = "\uD83C\uDFE0 Home")
        val ordinary = listOf(regular, lte, homeRoad)
        val profile = TunnelProfile(
            version = 1,
            profileId = "p1",
            subscriptionId = "sub-1",
            issuedAt = "2027-01-01T11:59:00Z",
            tsubasa = TsubasaProfileBlock(
                state = TsubasaProfileState.READY,
                revision = 1,
                validUntil = "2027-01-02T12:00:00Z",
                deviceId = deviceId,
                locations = listOf(
                    tsubasaLocation("de-ok", "de1.example.net", 443, "a1"),
                    tsubasaLocation("de-wrong-port", "de1.example.net", 8443, "a2"),
                    tsubasaLocation("lte-nope", "lte.example.net", 443, "a3"),
                    tsubasaLocation("home-nope", "home.example.net", 443, "a4"),
                    tsubasaLocation("orphan-nope", "hidden.example.net", 443, "a5"),
                ),
            ),
        )

        val servers = preparer.prepareTsubasaServers(profile, ordinary, ordinary, gameOnly = false)
        assertEquals(listOf("tsubasa:de-ok"), servers.map { it.id })
    }

    @Test
    fun `ServerProtocolGroups attaches Tsubasa to exact allowed ordinary location card`() {
        val vlessDe = vlessServer("v-de", "de1.example.net", 443, country = "DE")
        val vlessDeAltPort = vlessServer("v-de-alt", "de1.example.net", 8443, country = "DE")
        val tsubasaDe = tsubasaServer("de-fra", "de1.example.net", 443, country = "DE")
        val lteDe = vlessServer("lte-de", "de1.example.net", 443, country = "DE")
            .copy(category = TunnelServerCategory.MOBILE)

        val groups = groupProtocolVariants(listOf(vlessDe, vlessDeAltPort, tsubasaDe, lteDe))
        val firstGroup = groups.first()
        assertEquals(listOf("v-de", "tsubasa:de-fra"), firstGroup.variants.map { it.id })
        assertEquals(listOf("VLESS", "Tsubasa"), firstGroup.variants.map { it.protocol().label })
        assertEquals(tsubasaDe, firstGroup.active("tsubasa:de-fra"))
        assertEquals(vlessDe, firstGroup.active(null))
        // Mobile server stays completely separate
        assertEquals(listOf("lte-de"), groups.last().variants.map { it.id })
        // ServerPinger never marks silent Tsubasa UDP as down or sends bogus TCP/QUIC probes
        assertFalse(ServerPinger.silenceMeansDown(tsubasaDe))
        assertNull(runBlocking { ServerPinger.measure(tsubasaDe) })
    }

    @Test
    fun `XrayConfigBuilder withTsubasaProxy injects loopback socks scrubs secrets and preserves policies`() {
        val vless = vlessServer("v-de", "198.51.100.1", 443)
        val tsubasa = tsubasaServer("de-fra", "198.51.100.1", 443)
        val profile = PreparedTunnelProfile(
            version = 1,
            profileId = "p1",
            subscriptionId = "sub-1",
            issuedAt = "2027-01-01T11:59:00Z",
            subscriptionExpiresAt = "2027-02-01T00:00:00Z",
            servers = listOf(vless, tsubasa),
            directCidrs = listOf("203.0.113.0/24"),
            directDomains = listOf("domain:mybank.ru"),
            proxyDomains = listOf("domain:work.example"),
            directApps = listOf("ru.bank.app"),
        )
        val proxy = LocalProxyEndpoint("127.0.0.1", 43_210, "u".repeat(24), "p".repeat(48))
        val adBlock = AppAdBlockRouting.forOwners(
            settings = AppAdBlockSettings(mode = AppAdBlockMode.ALL_EXCEPT),
            domains = setOf("ads.example.com"),
            owners = mapOf(10123 to setOf("com.example.ads"), 10124 to setOf("ru.bank.app")),
            splitMode = SplitTunnelMode.DISALLOWED,
            splitPackages = setOf("ru.bank.app"),
            vpnPackage = "com.leviknet.vpn",
        )
        val builder = XrayConfigBuilder(json = json, clock = clock, appAdBlock = adBlock)
        val proxiedProfile = builder.withTsubasaProxy(profile, tsubasa.id, proxy)

        // Proxied server copy has ALL transport configs/secrets scrubbed; original server is untouched
        val proxiedServer = proxiedProfile.servers.first()
        assertEquals(TunnelEngineKind.XRAY, proxiedServer.engine)
        assertNull(proxiedServer.tsubasaConfig)
        assertNull(proxiedServer.tuicConfig)
        assertNull(proxiedServer.trustTunnelConfig)
        assertNull(proxiedServer.relayConfig)
        assertEquals(validPsk, tsubasa.tsubasaConfig!!.endpoints.first().secret)
        assertFalse(tsubasa.outbound.toString().contains(validPsk))
        assertFalse(tsubasa.outbound.toString().contains(proxy.password))

        val builtJson = builder.build(
            profile = proxiedProfile,
            selectedServerId = tsubasa.id,
            tunFileDescriptor = 42,
            routingPreset = RoutingPreset.BYPASS_RU,
            primaryDnsIp = "1.1.1.1",
            secondaryDnsIp = "8.8.8.8",
            dohEndpoint = "https://1.1.1.1/dns-query",
            antiDpiEnabled = true, // Even if caller passes true, loopback socks must NOT be fragmented
        )
        // Upstream Tsubasa PSK MUST NEVER appear in Xray config JSON
        assertFalse(builtJson.contains(validPsk))

        val parsed = json.parseToJsonElement(builtJson).jsonObject
        val firstOutbound = parsed.getValue("outbounds").jsonArray.first().jsonObject
        assertEquals("socks", firstOutbound.getValue("protocol").jsonPrimitive.content)
        assertEquals(tsubasa.tag, firstOutbound.getValue("tag").jsonPrimitive.content)
        assertFalse(firstOutbound.containsKey("streamSettings"))
        val settings = firstOutbound.getValue("settings").jsonObject
        assertEquals("127.0.0.1", settings.getValue("address").jsonPrimitive.content)
        assertEquals(43_210, settings.getValue("port").jsonPrimitive.int)
        assertEquals("u".repeat(24), settings.getValue("user").jsonPrimitive.content)
        assertEquals("p".repeat(48), settings.getValue("pass").jsonPrimitive.content)

        // DNS, IPv6 block, LAN direct CIDRs, account rules, and adblock preserved
        val dnsServers = parsed.getValue("dns").jsonObject.getValue("servers").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(dnsServers.contains("https://1.1.1.1/dns-query"))
        assertTrue(dnsServers.contains("1.1.1.1"))
        val rulesText = parsed.getValue("routing").jsonObject.getValue("rules").toString()
        assertTrue(rulesText.contains("::/0"))
        assertTrue(rulesText.contains("192.168.0.0/16"))
        assertTrue(rulesText.contains("203.0.113.0/24"))
        assertTrue(rulesText.contains("domain:mybank.ru"))
        assertTrue(rulesText.contains("domain:work.example"))
        assertTrue(rulesText.contains("domain:ads.example.com"))

        // Kill-switch blackhole still works independently
        val killSwitch = json.parseToJsonElement(builder.buildKillSwitchConfig(42)).jsonObject
        assertEquals("blackhole", killSwitch.getValue("outbounds").jsonArray.single().jsonObject.getValue("protocol").jsonPrimitive.content)
    }

    @Test
    fun `Smart Auto gating and mandatory service-route exclusion hold strictly`() {
        val vless = vlessServer("v-de", "198.51.100.1", 443)
        val tsubasa = tsubasaServer("de-fra", "198.51.100.1", 443)

        // Default (manual-first, flag OFF): excluded from automatic selection and Smart Auto
        assertFalse(tsubasa.isEligibleForAutomaticSelection())
        assertFalse(tsubasa.isSmartAutoCandidate())

        // With feature flag ON: admitted when no mandatory service routes apply
        assertTrue(tsubasa.isEligibleForAutomaticSelection(tsubasaAutoEnabled = true))
        assertTrue(tsubasa.isSmartAutoCandidate(tsubasaAutoEnabled = true))
        assertEquals(listOf(vless, tsubasa), networkHandoverCandidates(listOf(vless, tsubasa), policy = null, tsubasaAutoEnabled = true))

        // Mandatory service routes ALWAYS exclude Tsubasa even if Smart Auto flag is ON
        val policy = ServiceRouteProfile(
            version = 1,
            revision = 1,
            fingerprint = "a".repeat(64),
            rules = listOf(
                ServiceRouteRule(
                    id = "r1",
                    domains = listOf("domain:example.ru"),
                    route = ServiceRouteTarget("country", countryCode = "DE"),
                    fallback = ServiceRouteTarget("main"),
                    source = "domain",
                    label = "example.ru",
                ),
            ),
            exits = listOf(
                ServiceRouteExit(
                    exitId = "de-1",
                    name = "Germany",
                    countryCode = "DE",
                    state = "enabled",
                    role = "ordinary",
                    endpoints = listOf(ServiceRouteEndpoint("198.51.100.1", 443, "vless")),
                ),
            ),
        )
        assertNull(policy.exitFor(tsubasa))
        val profile = PreparedTunnelProfile(1, "p1", "sub-1", "2027-01-01T00:00:00Z", servers = listOf(vless, tsubasa), serviceRoutes = policy)
        assertFalse(policy.appliesTo(profile, tsubasa))
        assertEquals(listOf(vless), networkHandoverCandidates(listOf(vless, tsubasa), policy = policy, tsubasaAutoEnabled = true))
    }

    @Test
    fun `mandatory service route policy cached on Tsubasa refresh makes subsequent prepareCachedServiceRoutes fail closed without loop`() {
        val owner = "a".repeat(64)
        val subscriptionId = "sub-1"
        val policy = ServiceRouteProfile(
            version = 1,
            revision = 3,
            fingerprint = "b".repeat(64),
            rules = listOf(
                ServiceRouteRule(
                    id = "r1",
                    domains = listOf("domain:example.ru"),
                    route = ServiceRouteTarget("country", countryCode = "DE"),
                    fallback = ServiceRouteTarget("main"),
                    source = "domain",
                    label = "example.ru",
                ),
            ),
            exits = listOf(
                ServiceRouteExit(
                    exitId = "de-1",
                    name = "Germany",
                    countryCode = "DE",
                    state = "enabled",
                    role = "ordinary",
                    endpoints = listOf(ServiceRouteEndpoint("198.51.100.1", 443, "vless")),
                ),
            ),
        )

        // Before refresh: no cached policy -> pending when enabled
        assertEquals(
            "pending" to null,
            evaluateTsubasaServiceRouteState(subscriptionId, owner, pending = null, stored = null, enabled = true),
        )

        // Refresh observes mandatory rules while on Tsubasa -> records both in-memory pending and persisted cache
        val (cachedPending, cachedDiskSet) = recordMandatoryTsubasaServiceRoutePolicy(
            subscriptionId = subscriptionId,
            owner = owner,
            policy = policy,
            currentPending = null,
            currentDiskSet = AppRepository.CachedServiceRouteSet(),
        )
        assertEquals(policy, cachedPending.policy)
        val persistedPolicy = cachedDiskSet.records.single { it.belongsTo(subscriptionId, owner) }.policy
        assertEquals(policy, persistedPolicy)

        // Subsequent prepareCachedServiceRoutes in same process immediately fails closed -> unsupported / tsubasa_not_supported
        assertEquals(
            "unsupported" to "tsubasa_not_supported",
            evaluateTsubasaServiceRouteState(subscriptionId, owner, pending = cachedPending, stored = null, enabled = true),
        )
        // Subsequent prepareCachedServiceRoutes after process restart (pending == null, disk present) also fails closed
        assertEquals(
            "unsupported" to "tsubasa_not_supported",
            evaluateTsubasaServiceRouteState(subscriptionId, owner, pending = null, stored = persistedPolicy, enabled = true),
        )
        // Unrelated owner / subscription does not inherit cached policy
        assertEquals(
            "pending" to null,
            evaluateTsubasaServiceRouteState("sub-other", owner, pending = cachedPending, stored = null, enabled = true),
        )
        assertEquals(
            "pending" to null,
            evaluateTsubasaServiceRouteState(subscriptionId, "c".repeat(64), pending = cachedPending, stored = null, enabled = true),
        )
    }

    @Test
    fun `reconnect resolves Tsubasa server from persisted profile when in-memory profile is null and classifies module unavailable as CORE_UNAVAILABLE`() {
        val vless = vlessServer("v-de", "198.51.100.1", 443)
        val tsubasa = tsubasaServer("de-fra", "198.51.100.1", 443)
        val persisted = PreparedTunnelProfile(
            version = 1,
            profileId = "p1",
            subscriptionId = "sub-1",
            issuedAt = "2027-01-01T00:00:00Z",
            subscriptionExpiresAt = "2027-01-02T00:00:00Z",
            servers = listOf(vless, tsubasa),
        )

        // Always-on / tile / widget / OS restart: inMemoryProfile is null -> resolves from persisted profile cleanly
        val resolved = resolveActiveTsubasaServerForReconnect(
            inMemoryProfile = null,
            readPersistedProfile = { persisted },
            subscriptionId = "sub-1",
            serverId = tsubasa.id,
        )
        assertEquals(tsubasa, resolved)

        // When in-memory profile IS loaded and Tsubasa was revoked/removed -> returns null (never resurrects stale disk copy)
        val revokedInMemory = persisted.copy(servers = listOf(vless))
        assertNull(
            resolveActiveTsubasaServerForReconnect(
                inMemoryProfile = revokedInMemory,
                readPersistedProfile = { persisted },
                subscriptionId = "sub-1",
                serverId = tsubasa.id,
            ),
        )
        // Subscription mismatch also fails closed
        assertNull(
            resolveActiveTsubasaServerForReconnect(
                inMemoryProfile = null,
                readPersistedProfile = { persisted },
                subscriptionId = "sub-other",
                serverId = tsubasa.id,
            ),
        )

        // Failure classification maps module_unavailable / policy / ABI errors to CORE_UNAVAILABLE (never NETWORK)
        assertEquals(VpnFailure.CORE_UNAVAILABLE, classifyTunnelEngineFailure("tsubasa_module_unavailable"))
        assertEquals(VpnFailure.CORE_UNAVAILABLE, classifyTunnelEngineFailure("tsubasa_denied_by_policy"))
        assertEquals(VpnFailure.CORE_UNAVAILABLE, classifyTunnelEngineFailure("tsubasa_module_denied"))
        assertEquals(VpnFailure.CORE_UNAVAILABLE, classifyTunnelEngineFailure("tsubasa_module_disabled"))
        assertEquals(VpnFailure.CORE_UNAVAILABLE, classifyTunnelEngineFailure("tsubasa_incompatible_with_apk"))
        assertEquals(VpnFailure.CORE_UNAVAILABLE, classifyTunnelEngineFailure("tsubasa_load_failed"))
        assertEquals(VpnFailure.INVALID_PROFILE, classifyTunnelEngineFailure("tsubasa_revoked"))
        assertEquals(VpnFailure.INVALID_PROFILE, classifyTunnelEngineFailure("tsubasa_service_routes_unsupported"))
        assertEquals(VpnFailure.NETWORK, classifyTunnelEngineFailure("tsubasa_handshake_failed"))
    }

    @Test
    fun `telemetry schema, remote config switches, SSE event, and profile headers match Air contract`() {
        val recorder = SessionRecorder(
            client = TelemetryClientInfo("2.9.0", "15", "google"),
            trigger = SessionTrigger.USER,
            settings = TelemetrySessionSettings(killSwitch = true, autoRecovery = true, splitTunnel = false, batteryUnrestricted = true),
            now = { 1_000_000L },
            sid = "8a1c0000-0000-4000-8000-000000000099",
        )
        recorder.attempt("Germany", TelemetryProtocol.TSUBASA, AttemptCause.INITIAL)
        recorder.setTsubasa(
            TsubasaTelemetry(
                moduleVer = "1.314.72-levik.1",
                abi = "arm64-v8a",
                hostApi = 1,
                generation = "gen2",
                presetId = "balanced-v1",
                stage = TsubasaTelemetryStage.VERIFIED,
                fallback = true,
                fallbackCode = "load_failed",
                fecOverheadPct = 18,
                lossPct = 2,
                rttMs = 45,
            ),
        )
        val snap = recorder.snapshot()
        val attemptProto = snap.getValue("timeline").jsonArray.first().jsonObject.getValue("proto").jsonPrimitive.content
        assertEquals("tsubasa", attemptProto)
        val tsubasaObj = snap.getValue("tsubasa").jsonObject
        assertEquals("1.314.72-levik.1", tsubasaObj.getValue("moduleVer").jsonPrimitive.content)
        assertEquals("arm64-v8a", tsubasaObj.getValue("abi").jsonPrimitive.content)
        assertEquals(1, tsubasaObj.getValue("hostApi").jsonPrimitive.int)
        assertEquals("gen2", tsubasaObj.getValue("generation").jsonPrimitive.content)
        assertEquals("balanced-v1", tsubasaObj.getValue("presetId").jsonPrimitive.content)
        assertEquals("verified", tsubasaObj.getValue("stage").jsonPrimitive.content)
        assertEquals("true", tsubasaObj.getValue("fallback").jsonPrimitive.content)
        assertEquals("load_failed", tsubasaObj.getValue("fallbackCode").jsonPrimitive.content)
        assertEquals(18, tsubasaObj.getValue("fecOverheadPct").jsonPrimitive.int)
        assertEquals(2, tsubasaObj.getValue("lossPct").jsonPrimitive.int)
        assertEquals(45, tsubasaObj.getValue("rttMs").jsonPrimitive.int)

        // TunnelTelemetry mapping
        val tsubasaServer = tsubasaServer("de-fra", "198.51.100.1", 443)
        assertEquals(TelemetryProtocol.TSUBASA, tsubasaServer.telemetryProtocol())
        assertEquals("Tsubasa", smartProtocolLabel("tsubasa"))
        assertEquals(
            AttemptStage.CORE to "tsubasa_load_failed",
            classifyTunnelFailure(TunnelEngineFailureException("tsubasa_load_failed"), AttemptStage.HANDSHAKE, "core_start_failed"),
        )
        assertEquals(
            AttemptStage.PROFILE to "tsubasa_revoked",
            classifyTunnelFailure(TunnelEngineFailureException("tsubasa_revoked"), AttemptStage.CORE, "x"),
        )

        // RemoteConfig global + operator disable for tsubasa, default-off flags, coreCatalogRevisions
        val cfgRaw = Json.parseToJsonElement(
            """{
                "ok": true,
                "disabled_protocols": {"global": ["tsubasa"], "operator": ["tsubasa"]},
                "coreCatalogRevisions": {"tsubasa": 12, "BAD!": 3, "tuic": -1}
            }""",
        )
        val cfg = requireNotNull(RemoteConfigPolicy.parse(cfgRaw))
        val stored = RemoteConfigPolicy.merge(null, cfgRaw, cfg, 1_000L, direct = true)
        assertTrue(RemoteConfigPolicy.isProtocolDisabled("tsubasa", stored, emptySet(), 1_000L))
        assertTrue(RemoteConfigPolicy.isProtocolDisabled("tsubasa", null, cfg.disabledProtocols.operator, 1_000L))
        assertFalse(RemoteConfigPolicy.flagEnabled(cfg, RemoteConfigPolicy.FLAG_TSUBASA_SMART_AUTO, "salt"))
        assertFalse(RemoteConfigPolicy.flagEnabled(cfg, RemoteConfigPolicy.FLAG_TSUBASA_CORE_UPDATES, "salt"))
        assertEquals(mapOf("tsubasa" to 12L), cfg.coreCatalogRevisions)
        assertEquals(LiveEvent.TSUBASA, LiveEvent.of("tsubasa"))

        // Profile headers
        val enabledHeaders = buildDirectProfileHeaders(
            mapOf("X-Levik-Tsubasa" to "1", "X-Levik-Tsubasa-Generations" to "gen2,gen1"),
            tsubasaRevisionHint = 42L,
        )
        assertEquals("1", enabledHeaders["X-Levik-Tsubasa"])
        assertEquals("gen2,gen1", enabledHeaders["X-Levik-Tsubasa-Generations"])
        assertEquals("42", enabledHeaders["X-Levik-Tsubasa-Revision"])

        val disabledHeaders = buildDirectProfileHeaders(emptyMap(), tsubasaRevisionHint = 42L)
        assertFalse("X-Levik-Tsubasa" in disabledHeaders)
        assertFalse("X-Levik-Tsubasa-Generations" in disabledHeaders)
        assertFalse("X-Levik-Tsubasa-Revision" in disabledHeaders)
    }

    @Test
    fun `TsubasaRevisionSyncThrottler enforces jitter backoff and stays under rate limit`() {
        var nowMs = 1_000_000L
        val throttler = TsubasaRevisionSyncThrottler(
            minIntervalMs = 60_000L,
            windowMs = 600_000L,
            maxRequestsPerWindow = 6,
            baseBackoffMs = 30_000L,
            maxBackoffMs = 300_000L,
            minJitterMs = 2_000L,
            maxJitterMs = 10_000L,
            nowMs = { nowMs },
            jitterFraction = { 0.5 },
        )
        // Initial delay is pure jitter (6s)
        assertEquals(6_000L, throttler.nextDelayMs())
        assertTrue(throttler.tryAcquire())
        // Second immediate call rejected due to minInterval
        assertFalse(throttler.tryAcquire())

        // Failure triggers exponential backoff
        throttler.recordFailure()
        nowMs += 60_000L
        assertTrue(throttler.tryAcquire()) // 30s backoff elapsed during 60s wait
        throttler.recordFailure() // 2nd consecutive failure -> 60s backoff
        nowMs += 59_000L
        assertFalse(throttler.tryAcquire())
        nowMs += 1_000L
        assertTrue(throttler.tryAcquire())
        throttler.recordSuccess()

        // Exhaust 6/10min budget
        repeat(3) {
            nowMs += 60_000L
            assertTrue(throttler.tryAcquire())
        }
        nowMs += 60_000L
        assertFalse("7th auto refresh within 10 min must be blocked", throttler.tryAcquire())
        // After 10-minute rolling window expires, budget opens again
        nowMs += 600_000L
        assertTrue(throttler.tryAcquire())
    }

    @Test
    fun `SubscriptionSyncWorker detects revoked Tsubasa session and triggers fail-closed disconnect`() {
        val vless = vlessServer("v-de", "198.51.100.1", 443)
        val tsubasa = tsubasaServer("de-fra", "198.51.100.1", 443)
        val withoutTsubasa = PreparedTunnelProfile(1, "p1", "sub-1", "2027-01-01T00:00:00Z", servers = listOf(vless))
        val withTsubasa = withoutTsubasa.copy(servers = listOf(vless, tsubasa))

        assertTrue(
            tsubasaRevocationRequiresDisconnect(
                currentEngine = TunnelEngineKind.LEVIK_TSUBASA,
                currentServerId = tsubasa.id,
                refreshedProfile = withoutTsubasa,
                connectionState = VpnConnectionState.CONNECTED,
            ),
        )
        assertFalse(
            tsubasaRevocationRequiresDisconnect(
                currentEngine = TunnelEngineKind.LEVIK_TSUBASA,
                currentServerId = tsubasa.id,
                refreshedProfile = withTsubasa,
                connectionState = VpnConnectionState.CONNECTED,
            ),
        )
        assertFalse(
            tsubasaRevocationRequiresDisconnect(
                currentEngine = TunnelEngineKind.LEVIK_TSUBASA,
                currentServerId = tsubasa.id,
                refreshedProfile = withoutTsubasa,
                connectionState = VpnConnectionState.DISCONNECTED,
            ),
        )
    }

    private fun baseProfileJson(tsubasaJson: String? = null): String {
        val tsubasaField = tsubasaJson?.let { ",\n  \"tsubasa\": $it" }.orEmpty()
        return """
        {
          "version": 1,
          "profileId": "profile-123",
          "subscriptionId": "subscription-123",
          "issuedAt": "2027-01-01T11:59:00Z",
          "subscriptionExpiresAt": "2027-02-01T12:00:00Z",
          "source": {
            "mediaType": "text/plain",
            "content": "vless://example"
          },
          "routing": {
            "policyVersion": 3,
            "directCidrs": ["192.0.2.0/24"],
            "directDomains": ["domain:example.org"],
            "proxyDomains": ["domain:blocked.example"]
          }$tsubasaField
        }
        """.trimIndent()
    }

    private fun locationJson(
        host: String = "198.51.100.10",
        ports: String = "[44301, 44302]",
        secret: String = validPsk,
        expiresAt: String = "2027-01-02T12:00:00Z",
    ): String = """
    {
      "locationId": "de-fra",
      "countryCode": "DE",
      "displayName": "Германия",
      "sourceHost": "de1.example.net",
      "sourcePort": 443,
      "endpoints": [{
        "assignmentId": "asgn-1",
        "role": "primary",
        "host": "$host",
        "ports": $ports,
        "generation": "gen2",
        "requiredCapabilities": ["streams", "datagrams"],
        "credentialId": "cred_1",
        "secret": "$secret",
        "expiresAt": "$expiresAt",
        "presetId": "balanced-v1"
      }]
    }
    """.trimIndent()

    private fun validTsubasaJson(
        validUntil: String = "2027-01-02T12:00:00Z",
        host: String = "198.51.100.10",
        ports: String = "[44301, 44302]",
        secret: String = validPsk,
    ): String = """
    {
      "schema": 1,
      "state": "ready",
      "revision": 42,
      "validUntil": "$validUntil",
      "deviceId": "$deviceId",
      "locations": [${locationJson(host = host, ports = ports, secret = secret)}]
    }
    """.trimIndent()

    private fun vlessServer(id: String, host: String, port: Int, country: String = "DE"): TunnelServer =
        TunnelServer(
            id = id,
            tag = "tag-$id",
            name = "Germany $id",
            countryCode = country,
            outbound = buildJsonObject {
                put("tag", "tag-$id")
                put("protocol", "vless")
                put("settings", buildJsonObject {
                    put("vnext", buildJsonArray {
                        add(buildJsonObject {
                            put("address", host)
                            put("port", port)
                            put("users", buildJsonArray {
                                add(buildJsonObject {
                                    put("id", "11111111-1111-4111-8111-111111111111")
                                    put("encryption", "none")
                                })
                            })
                        })
                    })
                })
            },
            engine = TunnelEngineKind.XRAY,
            category = TunnelServerCategory.REGULAR,
        )

    private fun tsubasaLocation(
        locationId: String,
        sourceHost: String,
        sourcePort: Int,
        assignmentId: String,
        secret: String = validPsk,
    ) = TsubasaLocation(
        locationId = locationId,
        countryCode = "DE",
        displayName = "Germany",
        sourceHost = sourceHost,
        sourcePort = sourcePort,
        endpoints = listOf(
            TsubasaEndpoint(
                assignmentId = assignmentId,
                role = TsubasaEndpointRole.PRIMARY,
                host = "198.51.100.10",
                ports = listOf(44301),
                generation = "gen2",
                requiredCapabilities = listOf("streams", "datagrams"),
                credentialId = "cred_$assignmentId",
                secret = secret,
                expiresAt = "2027-01-02T12:00:00Z",
                presetId = "balanced-v1",
            ),
        ),
    )

    private fun tsubasaServer(
        locationId: String,
        sourceHost: String,
        sourcePort: Int,
        country: String = "DE",
    ): TunnelServer {
        val loc = tsubasaLocation(locationId, sourceHost, sourcePort, "asgn-$locationId")
        val tag = tsubasaServerTag(locationId)
        return TunnelServer(
            id = tsubasaServerId(locationId),
            tag = tag,
            name = "Germany",
            countryCode = country,
            outbound = buildJsonObject {
                put("tag", tag)
                put("protocol", "tsubasa")
                put("settings", buildJsonObject {
                    put("address", "198.51.100.10")
                    put("port", 44301)
                })
            },
            engine = TunnelEngineKind.LEVIK_TSUBASA,
            category = TunnelServerCategory.REGULAR,
            tsubasaConfig = TsubasaServerConfig(
                locationId = locationId,
                sourceHost = sourceHost,
                sourcePort = sourcePort,
                revision = 42L,
                validUntil = "2027-01-02T12:00:00Z",
                endpoints = loc.endpoints,
            ),
        )
    }
}
