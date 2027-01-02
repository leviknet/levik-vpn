package com.leviknet.vpn.vpn

import com.leviknet.vpn.core.network.WhitelistMode
import com.leviknet.vpn.core.platform.SmartRouteResource
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.random.Random
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BatteryOptimizationVpnTest {
    private val minute = 60_000L

    @Test
    fun `repeated unknown allowlist probes back off instead of polling every 30s forever`() {
        val schedule = AllowlistProbeSchedule()
        repeat(4) { schedule.next(WhitelistMode.ACTIVE, onMobileServer = false) }
        val unknownWaits = List(6) { schedule.next(WhitelistMode.UNKNOWN, onMobileServer = false) }
        assertEquals(listOf(30_000L, 30_000L, 2 * minute, 2 * minute, 5 * minute, 5 * minute), unknownWaits)
        // Transitioning back to a real answer resets immediately to 30s.
        assertEquals(30_000L, schedule.next(WhitelistMode.ACTIVE, onMobileServer = false))

        val mobileSchedule = AllowlistProbeSchedule()
        val mobileUnknown = List(6) { mobileSchedule.next(WhitelistMode.UNKNOWN, onMobileServer = true) }
        assertEquals(2 * minute, mobileUnknown.last())
    }

    @Test
    fun `smart auto steady healthy rounds back off and failures override immediately`() {
        assertEquals(30_000L, SmartAutoProbeSchedule.intervalMs(0, false, false, metered = false, stableGoodRounds = 1))
        assertEquals(90_000L, SmartAutoProbeSchedule.intervalMs(0, false, false, metered = true, stableGoodRounds = 1))
        assertEquals(2 * minute, SmartAutoProbeSchedule.intervalMs(0, false, false, metered = false, stableGoodRounds = 2))
        assertEquals(3 * minute, SmartAutoProbeSchedule.intervalMs(0, false, false, metered = true, stableGoodRounds = 3))
        assertEquals(5 * minute, SmartAutoProbeSchedule.intervalMs(0, false, false, metered = false, stableGoodRounds = 4))
        assertEquals(10 * minute, SmartAutoProbeSchedule.intervalMs(0, false, false, metered = true, stableGoodRounds = 10))
        // Failure or pending switch immediately returns to fast intervals despite high stableGoodRounds.
        assertEquals(2_000L, SmartAutoProbeSchedule.intervalMs(1, false, false, metered = true, stableGoodRounds = 10))
        assertEquals(2_000L, SmartAutoProbeSchedule.intervalMs(0, true, false, metered = false, stableGoodRounds = 10))
        assertEquals(30_000L, SmartAutoProbeSchedule.intervalMs(0, false, true, metered = true, stableGoodRounds = 10))
        assertEquals(2_000L, SmartAutoProbeSchedule.intervalMs(0, false, false, metered = true, unconfirmedRounds = 1, stableGoodRounds = 10))
    }

    @Test
    fun `smart auto evidence retains bandwidth across 30m cadence while keeping 5m data proof TTL`() {
        val metric = SmartRouteMeasurement(listOf(40.0, 45.0), 2, 120.0, 40.0, successfulTargets = setOf("a", "b"))
        val route = SmartRouteResource("r1" + "a".repeat(20), true, 1.0, "healthy", 0.1, 0.9)
        val cache = SmartAutoLiveEvidence(mapOf("a" to metric), mapOf("a" to route), 0L)
        assertFalse(cache.proven("a", SmartAutoLiveEvidence.TTL_MS))
        assertNotNull(cache.bandwidth("a", SmartAutoLiveEvidence.TTL_MS))
        assertNotNull(cache.bandwidth("a", SmartAutoLiveEvidence.BANDWIDTH_TTL_MS - 1L))
        assertNull(cache.bandwidth("a", SmartAutoLiveEvidence.BANDWIDTH_TTL_MS))
    }

    @Test
    fun `service route interval backs off when healthy and sleeps on screen off`() {
        assertEquals(10_000L, serviceRouteProbeIntervalMs(0, interactive = true))
        assertEquals(10_000L, serviceRouteProbeIntervalMs(1, interactive = true))
        assertEquals(30_000L, serviceRouteProbeIntervalMs(2, interactive = true))
        assertEquals(60_000L, serviceRouteProbeIntervalMs(4, interactive = true))
        assertEquals(120_000L, serviceRouteProbeIntervalMs(6, interactive = true))
        assertEquals(10_000L, serviceRouteProbeIntervalMs(0, interactive = false))
        assertEquals(10 * minute, serviceRouteProbeIntervalMs(2, interactive = false))
    }

    @Test
    fun `service route runtime pauses probes when steady and screen off then wakes immediately on screen on`() = runTest {
        val folder = Files.createTempDirectory(Paths.get("/tmp"), "sr-power-").toFile()
        val server = TunnelServer(
            "a",
            "a",
            "a",
            "DE",
            Json.parseToJsonElement("""{"tag":"a","protocol":"vless","settings":{"address":"192.0.2.1","port":443}}""").jsonObject,
        )
        val policy = ServiceRouteProfile(
            1,
            1,
            "b".repeat(64),
            listOf(ServiceRouteRule("main", listOf("full:main.example"), ServiceRouteTarget("main"), ServiceRouteTarget("block"), "domain", "Main")),
            listOf(ServiceRouteExit(server.id, server.name, server.countryCode, "enabled", "ordinary", listOf(ServiceRouteEndpoint("192.0.2.1", 443, "vless")))),
        )
        val profile = PreparedTunnelProfile(1, "test", "subscription", "2026-10-30T00:00:00Z", servers = listOf(server), serviceRoutes = policy)
        val config = requireNotNull(ServiceRouteConfig.prepare(profile, server, folder, true))
        val live = SmartAutoLiveConfig(listOf(server), "a", folder, config)
        val interactive = MutableStateFlow(true)
        var probes = 0
        val runtime = ServiceRouteRuntime(
            config = config,
            scope = backgroundScope,
            automatic = live,
            effects = ServiceRouteRuntimeEffects(
                write = { _, _ -> },
                probe = { probes++; true },
                dns = { true },
            ),
            dispatcher = StandardTestDispatcher(testScheduler),
            interactive = interactive,
        ) {}
        try {
            runtime.start()
            runCurrent() // Round 1 -> steadyHealthyRounds = 1, wait 10s
            assertEquals(1, probes)
            advanceTimeBy(10_001)
            runCurrent() // Round 2 -> steadyHealthyRounds = 2
            assertEquals(2, probes)
            // Turn screen off right before next sleep completes: wait extends to 10m.
            interactive.value = false
            advanceTimeBy(30_001)
            runCurrent() // Round 3 completes while screen off -> now sleeps 10m
            val probesAtSleep = probes
            advanceTimeBy(5 * minute)
            runCurrent()
            assertEquals("Steady screen-off runtime must not poll during sleep", probesAtSleep, probes)
            // Turning screen back on wakes immediately.
            interactive.value = true
            runCurrent()
            assertTrue("Runtime must wake immediately on screen-on", probes > probesAtSleep)
        } finally {
            runtime.close()
            live.close()
            config.close()
            folder.deleteRecursively()
        }
    }

    @Test
    fun `stats sample interval adapts to foreground and screen state`() {
        assertEquals(1_000L, statsSampleIntervalMs(foreground = true, interactive = true))
        assertEquals(30_000L, statsSampleIntervalMs(foreground = true, interactive = false))
        assertEquals(5_000L, statsSampleIntervalMs(foreground = false, interactive = true))
        assertEquals(30_000L, statsSampleIntervalMs(foreground = false, interactive = false))
    }

    @Test
    fun `trusttunnel outbound sets bounded idle_timeout for post-sleep recovery on H3 and H2`() {
        val h3 = buildJsonObject {
            configureTrustTunnelOutbound(
                TrustTunnelServerConfig(
                    address = "198.51.100.10",
                    port = 443,
                    username = "u",
                    password = "p",
                    serverName = "tt.example.net",
                    quic = true,
                ),
            )
        }
        val h2 = buildJsonObject {
            configureTrustTunnelOutbound(
                TrustTunnelServerConfig(
                    address = "198.51.100.10",
                    port = 443,
                    username = "u",
                    password = "p",
                    serverName = "tt.example.net",
                    quic = false,
                ),
            )
        }
        assertEquals("45s", h3["idle_timeout"]?.jsonPrimitive?.contentOrNull)
        assertEquals("true", h3["health_check"]?.jsonPrimitive?.contentOrNull)
        assertEquals("2m", h2["idle_timeout"]?.jsonPrimitive?.contentOrNull)
        assertEquals("true", h2["health_check"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `loopback socks adapter forwards device wake to prepared route probes`() = runTest {
        var probeWakes = 0
        var stopped = false
        val endpoint = LocalProxyEndpoint(
            address = "127.0.0.1",
            port = 10808,
            username = "u".repeat(18),
            password = "p".repeat(36),
        )
        val adapter = LoopbackSocksTunnelEngineAdapter(
            kind = TunnelEngineKind.LEVIK_TUIC,
            protocol = "tuic",
            xrayRuntime = XrayRuntime(Json),
            createSession = { _, _ -> error("not used") },
            createProbe = { _, _ ->
                object : NativeSocksSession {
                    override suspend fun prepare(): LocalProxyEndpoint = endpoint
                    override fun onDeviceWake() {
                        if (!stopped) probeWakes++
                    }
                    override fun stop() {
                        stopped = true
                    }
                }
            },
        )
        val server = TunnelServer(
            id = "tuic-1",
            tag = "tuic-1",
            name = "TUIC",
            countryCode = "DE",
            outbound = buildJsonObject {},
            engine = TunnelEngineKind.LEVIK_TUIC,
        )
        val env = TunnelEngineEnvironment(
            network = null,
            protector = TunnelFileDescriptorProtector { true },
            dnsServer = null,
            unboundSocketProtector = { true },
        )
        val probe = requireNotNull(adapter.prepareRouteProbe(server, env))
        assertEquals(endpoint, probe.proxy)
        probe.onDeviceWake()
        probe.onDeviceWake()
        assertEquals(2, probeWakes)
        probe.close()
        probe.onDeviceWake()
        assertEquals(2, probeWakes)
        // Calling onDeviceWake for an unknown owner with no session is a safe no-op.
        adapter.onDeviceWake(owner = 99L, prepared = null)
    }

    @Test
    fun `auto healing delay backs off progressively on steady healthy rounds and resets on failure`() {
        val rng = Random(42)
        assertTrue(autoHealingDelayMs(0, rng, healthyRounds = 0, metered = false) in 25_000L..45_000L)
        assertTrue(autoHealingDelayMs(0, rng, healthyRounds = 2, metered = false) in 90_000L..120_000L)
        assertTrue(autoHealingDelayMs(0, rng, healthyRounds = 2, metered = true) in 120_000L..180_000L)
        assertTrue(autoHealingDelayMs(0, rng, healthyRounds = 4, metered = false) in (4 * minute)..(5 * minute))
        assertTrue(autoHealingDelayMs(0, rng, healthyRounds = 6, metered = true) in (8 * minute)..(10 * minute))
        // Failures always recheck within 8–12s regardless of healthyRounds or metered status.
        assertTrue(autoHealingDelayMs(1, rng, healthyRounds = 10, metered = true) in 8_000L..12_000L)

        // Screen-on wakeup debounce stays capped at 45s even when metered steady backoff is 8–10m.
        assertEquals(30_000L, autoHealingScreenOnMinDelayMs(30_000L))
        assertEquals(45_000L, autoHealingScreenOnMinDelayMs(9 * minute))
        // PASSIVE_IDLE_ZERO_TX must never escalate steadyHealthyRounds past 1 (prevents 8–10m blind spot).
        assertEquals(1, nextAutoHealingSteadyHealthyRounds(1, AutoHealingPassiveResult.PASSIVE_IDLE_ZERO_TX))
        assertEquals(1, nextAutoHealingSteadyHealthyRounds(6, AutoHealingPassiveResult.PASSIVE_IDLE_ZERO_TX))
        // PASSIVE_ACTIVE_RX proves live data flow and advances steadyHealthyRounds cleanly.
        assertEquals(2, nextAutoHealingSteadyHealthyRounds(1, AutoHealingPassiveResult.PASSIVE_ACTIVE_RX))
        assertEquals(10, nextAutoHealingSteadyHealthyRounds(10, AutoHealingPassiveResult.PASSIVE_ACTIVE_RX))

        // Unsupported TrafficStats UID counters return null so SmartAutoLiveRuntime falls back to RPC.
        assertNull(supportedUidTrafficTotalOrNull(-1L, 100L))
        assertNull(supportedUidTrafficTotalOrNull(100L, -1L))
        assertEquals(350L, supportedUidTrafficTotalOrNull(200L, 150L))
    }

    @Test
    fun `auto healing passive health skips zero-tx idle probes after verification but enforces freeze and failure checks`() {
        val now = 200_000L
        // Initial unverified round (steadyHealthyRounds == 0) must run an active probe.
        assertEquals(
            AutoHealingPassiveResult.ACTIVE_PROBE_REQUIRED,
            evaluateAutoHealingPassiveHealth(
                failedRounds = 0,
                pendingAutoFallback = false,
                consecutiveActiveRxSkips = 0,
                rxSinceLastCheck = 0L,
                txSinceLastCheck = 0L,
                lastRxProgressAtMs = 0L,
                lastHealthyProbeAtMs = 0L,
                lastFreezeSuspectedAtMs = 0L,
                nowMs = now,
                networkValidated = true,
                steadyHealthyRounds = 0,
            ),
        )
        // Verified idle tunnel on validated network with <= 2 KiB TX skips active probe.
        assertEquals(
            AutoHealingPassiveResult.PASSIVE_IDLE_ZERO_TX,
            evaluateAutoHealingPassiveHealth(
                failedRounds = 0,
                pendingAutoFallback = false,
                consecutiveActiveRxSkips = 0,
                rxSinceLastCheck = 0L,
                txSinceLastCheck = 512L,
                lastRxProgressAtMs = 0L,
                lastHealthyProbeAtMs = now - 60_000L,
                lastFreezeSuspectedAtMs = 0L,
                nowMs = now,
                networkValidated = true,
                steadyHealthyRounds = 1,
            ),
        )
        // Real outbound TX without matching RX must actively probe (potential blackhole).
        assertEquals(
            AutoHealingPassiveResult.ACTIVE_PROBE_REQUIRED,
            evaluateAutoHealingPassiveHealth(
                failedRounds = 0,
                pendingAutoFallback = false,
                consecutiveActiveRxSkips = 0,
                rxSinceLastCheck = 0L,
                txSinceLastCheck = 8 * 1024L,
                lastRxProgressAtMs = 0L,
                lastHealthyProbeAtMs = now - 60_000L,
                lastFreezeSuspectedAtMs = 0L,
                nowMs = now,
                networkValidated = true,
                steadyHealthyRounds = 3,
            ),
        )
        // Unvalidated network or uncleared freeze suspicion always probes actively.
        assertEquals(
            AutoHealingPassiveResult.ACTIVE_PROBE_REQUIRED,
            evaluateAutoHealingPassiveHealth(
                failedRounds = 0,
                pendingAutoFallback = false,
                consecutiveActiveRxSkips = 0,
                rxSinceLastCheck = 0L,
                txSinceLastCheck = 0L,
                lastRxProgressAtMs = 0L,
                lastHealthyProbeAtMs = now - 60_000L,
                lastFreezeSuspectedAtMs = 0L,
                nowMs = now,
                networkValidated = false,
                steadyHealthyRounds = 3,
            ),
        )
        assertEquals(
            AutoHealingPassiveResult.ACTIVE_PROBE_REQUIRED,
            evaluateAutoHealingPassiveHealth(
                failedRounds = 0,
                pendingAutoFallback = false,
                consecutiveActiveRxSkips = 0,
                rxSinceLastCheck = 0L,
                txSinceLastCheck = 0L,
                lastRxProgressAtMs = 0L,
                lastHealthyProbeAtMs = now - 60_000L,
                lastFreezeSuspectedAtMs = now - 10_000L,
                nowMs = now,
                networkValidated = true,
                steadyHealthyRounds = 3,
            ),
        )
        // Recent active RX returns PASSIVE_ACTIVE_RX until cap is reached.
        assertEquals(
            AutoHealingPassiveResult.PASSIVE_ACTIVE_RX,
            evaluateAutoHealingPassiveHealth(
                failedRounds = 0,
                pendingAutoFallback = false,
                consecutiveActiveRxSkips = 2,
                rxSinceLastCheck = 16 * 1024L,
                txSinceLastCheck = 4 * 1024L,
                lastRxProgressAtMs = now - 5_000L,
                lastHealthyProbeAtMs = now - 120_000L,
                lastFreezeSuspectedAtMs = 0L,
                nowMs = now,
                networkValidated = true,
                steadyHealthyRounds = 3,
            ),
        )
        assertEquals(
            AutoHealingPassiveResult.ACTIVE_PROBE_REQUIRED,
            evaluateAutoHealingPassiveHealth(
                failedRounds = 0,
                pendingAutoFallback = false,
                consecutiveActiveRxSkips = 4,
                rxSinceLastCheck = 16 * 1024L,
                txSinceLastCheck = 4 * 1024L,
                lastRxProgressAtMs = now - 5_000L,
                lastHealthyProbeAtMs = now - 120_000L,
                lastFreezeSuspectedAtMs = 0L,
                nowMs = now,
                networkValidated = true,
                steadyHealthyRounds = 3,
            ),
        )
    }

    @Test
    fun `stats, tsubasa telemetry, device wake debounce, and sharing guest intervals adapt to power state`() {
        assertEquals(120_000L, statsSampleIntervalMs(foreground = false, interactive = false, idle = true))
        assertEquals(30_000L, statsSampleIntervalMs(foreground = false, interactive = false, idle = false))

        assertEquals(10_000L, tsubasaTelemetrySampleIntervalMs(foreground = true, interactive = true, hasTraffic = true, turboActive = false))
        assertEquals(10_000L, tsubasaTelemetrySampleIntervalMs(foreground = false, interactive = true, hasTraffic = false, turboActive = true))
        assertEquals(60_000L, tsubasaTelemetrySampleIntervalMs(foreground = true, interactive = true, hasTraffic = false, turboActive = false))
        assertEquals(60_000L, tsubasaTelemetrySampleIntervalMs(foreground = false, interactive = false, hasTraffic = true, turboActive = false))
        assertEquals(60_000L, tsubasaTelemetrySampleIntervalMs(foreground = false, interactive = false, hasTraffic = false, turboActive = true))
        assertNull(tsubasaTelemetrySampleIntervalMs(foreground = false, interactive = false, hasTraffic = false, turboActive = false))

        assertFalse(shouldTriggerEngineDeviceWake(dozeExit = false, screenOffDurationMs = 5_000L))
        assertTrue(shouldTriggerEngineDeviceWake(dozeExit = false, screenOffDurationMs = 15_000L))
        assertTrue(shouldTriggerEngineDeviceWake(dozeExit = true, screenOffDurationMs = 0L))

        assertEquals(5_000L, sharingGuestProbeIntervalMs(connected = false, steadyConnectedRounds = 5, interactive = false))
        assertEquals(5_000L, sharingGuestProbeIntervalMs(connected = true, steadyConnectedRounds = 1, interactive = true))
        assertEquals(30_000L, sharingGuestProbeIntervalMs(connected = true, steadyConnectedRounds = 2, interactive = true))
        assertEquals(60_000L, sharingGuestProbeIntervalMs(connected = true, steadyConnectedRounds = 2, interactive = false))
    }

    @Test
    fun `service route runtime does not immediately probe on brief screen glance during steady sleep`() = runTest {
        val folder = Files.createTempDirectory(Paths.get("/tmp"), "sr-glance-").toFile()
        val server = TunnelServer(
            "a",
            "a",
            "a",
            "DE",
            Json.parseToJsonElement("""{"tag":"a","protocol":"vless","settings":{"address":"192.0.2.1","port":443}}""").jsonObject,
        )
        val policy = ServiceRouteProfile(
            1,
            1,
            "b".repeat(64),
            listOf(ServiceRouteRule("main", listOf("full:main.example"), ServiceRouteTarget("main"), ServiceRouteTarget("block"), "domain", "Main")),
            listOf(ServiceRouteExit(server.id, server.name, server.countryCode, "enabled", "ordinary", listOf(ServiceRouteEndpoint("192.0.2.1", 443, "vless")))),
        )
        val profile = PreparedTunnelProfile(1, "test", "subscription", "2026-10-30T00:00:00Z", servers = listOf(server), serviceRoutes = policy)
        val config = requireNotNull(ServiceRouteConfig.prepare(profile, server, folder, true))
        val live = SmartAutoLiveConfig(listOf(server), "a", folder, config)
        val interactive = MutableStateFlow(true)
        var probes = 0
        val runtime = ServiceRouteRuntime(
            config = config,
            scope = backgroundScope,
            automatic = live,
            effects = ServiceRouteRuntimeEffects(
                write = { _, _ -> },
                probe = { probes++; true },
                dns = { true },
            ),
            dispatcher = StandardTestDispatcher(testScheduler),
            interactive = interactive,
        ) {}
        try {
            runtime.start()
            runCurrent()
            advanceTimeBy(10_001)
            runCurrent()
            interactive.value = false
            advanceTimeBy(30_001)
            runCurrent() // Enters steady screen-off sleep (minInteractiveDelayMs = 30s)
            val probesAtSleep = probes
            // Brief 5-second glance must NOT trigger an immediate probe.
            advanceTimeBy(5_000)
            interactive.value = true
            runCurrent()
            assertEquals(probesAtSleep, probes)
            // Once interactive wait (30s total) elapses with screen still on, probe runs.
            advanceTimeBy(25_001)
            runCurrent()
            assertTrue(probes > probesAtSleep)
        } finally {
            runtime.close()
            live.close()
            config.close()
            folder.deleteRecursively()
        }
    }
}
