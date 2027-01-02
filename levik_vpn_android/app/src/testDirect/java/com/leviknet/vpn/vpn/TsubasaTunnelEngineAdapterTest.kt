package com.leviknet.vpn.vpn

import com.leviknet.vpn.corehost.CoreFallbackReason
import com.leviknet.vpn.corehost.CoreHostClient
import com.leviknet.vpn.corehost.CoreHostException
import com.leviknet.vpn.corehost.CoreModuleCapabilities
import com.leviknet.vpn.corehost.CoreModuleId
import com.leviknet.vpn.corehost.CoreModuleLifecycleState
import com.leviknet.vpn.corehost.CoreModuleStatus
import com.leviknet.vpn.corehost.CorePowerMode
import com.leviknet.vpn.corehost.CoreSessionHandle
import com.leviknet.vpn.corehost.CoreSessionRequest
import com.leviknet.vpn.corehost.CoreSessionStats
import com.leviknet.vpn.corehost.TsubasaCoreConfig
import com.leviknet.vpn.ui.formatCoreModuleSummaryState
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TsubasaTunnelEngineAdapterTest {
    private val now = Instant.parse("2027-01-01T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val psk1 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 3).toByte() })
    private val psk2 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 9).toByte() })
    private val json = Json { ignoreUnknownKeys = false }

    private val proxyEndpoint = LocalProxyEndpoint("127.0.0.1", 45_123, "u".repeat(24), "p".repeat(48))

    private fun testEnvironment(terminalFailures: MutableList<String> = mutableListOf()) = TunnelEngineEnvironment(
        network = null,
        protector = TunnelFileDescriptorProtector { true },
        dnsServer = null,
        unboundSocketProtector = { true },
        terminalFailureHandler = { terminalFailures += it },
    )

    private fun endpoint(
        id: String,
        role: TsubasaEndpointRole = TsubasaEndpointRole.PRIMARY,
        host: String = "tsubasa1.example.net",
        ports: List<Int> = listOf(44301, 44302),
        generation: String = "gen2",
        secret: String = psk1,
        presetId: String = "balanced-v1",
        expiresAt: String = "2027-01-02T12:00:00Z",
    ) = TsubasaEndpoint(
        assignmentId = id,
        role = role,
        host = host,
        ports = ports,
        generation = generation,
        requiredCapabilities = listOf("streams", "datagrams"),
        credentialId = "cred_$id",
        secret = secret,
        expiresAt = expiresAt,
        presetId = presetId,
    )

    private fun serverConfig(vararg endpoints: TsubasaEndpoint) = TsubasaServerConfig(
        locationId = "de-fra",
        sourceHost = "de1.example.net",
        sourcePort = 443,
        revision = 10L,
        validUntil = "2027-01-02T12:00:00Z",
        endpoints = endpoints.toList(),
    )

    @Test
    fun `secondary binding stays in the host and is released on stop`() = runTest {
        val fakeHandle = FakeCoreSessionHandle(proxyEndpoint)
        val client = FakeCoreHostClient(onStart = { fakeHandle })
        var released = 0
        var binds = 0
        var isActivePath = false
        var rebind: (suspend () -> Boolean)? = null
        val path = object : TsubasaSecondaryPath {
            override fun setActive(active: Boolean) { isActivePath = active }
            override fun bind(fd: java.io.FileDescriptor): Boolean { binds++; return isActivePath }
            override fun close() { released++ }
        }
        val session = TsubasaCoreNativeSession(
            config = serverConfig(endpoint("dual", host = "198.51.100.77")),
            environment = testEnvironment().copy(
                tsubasaPath = { rebind = it; path },
                tsubasaTransport = TsubasaTransport.WIFI,
            ),
            coreHostClient = client, clock = clock, wakeScope = this,
        )
        session.prepare()
        val request = client.requests.single()
        assertTrue(request.alternatePath === path)
        assertEquals(TsubasaTransport.WIFI, request.primaryTransport)
        assertEquals(1, request.configSchema)
        assertEquals("198.51.100.77", json.decodeFromString(TsubasaCoreConfig.serializer(), request.configJson).host)
        path.setActive(true)
        assertTrue(path.bind(java.io.FileDescriptor()))
        assertEquals(1, binds)
        assertTrue(requireNotNull(rebind).invoke())
        assertEquals(1, fakeHandle.networkChangedCount)
        session.stop()
        session.stop()
        assertEquals(1, released)
        assertFalse(requireNotNull(rebind).invoke())
    }

    @Test
    fun discardedStatsAndQueuedWakeDoNotOutliveTheHandle() = runTest {
        val fake = FakeCoreSessionHandle(proxyEndpoint)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val handle = object : CoreSessionHandle by fake {
            override suspend fun stats(): CoreSessionStats {
                entered.complete(Unit)
                release.await()
                return fake.stats()
            }
        }
        val session = TsubasaCoreNativeSession(
            config = serverConfig(endpoint("late", host = "198.51.100.77")),
            environment = testEnvironment(),
            coreHostClient = FakeCoreHostClient(onStart = { handle }),
            clock = clock, wakeScope = this,
        )
        session.prepare()
        val snapshot = async { session.telemetrySnapshot() }
        entered.await()
        session.onDeviceWake()
        session.stop()
        release.complete(Unit)
        assertEquals(null, snapshot.await())
        assertEquals(0, fake.wakeCount)
        assertEquals(1, fake.stopCalls.size)
    }

    @Test
    fun `resolves hostname to literal IP maps secret to psk and verifies path only on explicit signal`() = runTest {
        val fakeHandle = FakeCoreSessionHandle(proxyEndpoint)
        val fakeClient = FakeCoreHostClient(onStart = { fakeHandle })
        val verifiedPairs = mutableListOf<Pair<String, String>>()

        val session = TsubasaCoreNativeSession(
            config = serverConfig(endpoint("asgn-1", host = "edge.example.net")),
            environment = testEnvironment(),
            coreHostClient = fakeClient,
            clock = clock,
            hostResolver = { host, _ -> if (host == "edge.example.net") "198.51.100.77" else null },
            wakeScope = this,
            onEndpointVerified = { id, sha -> verifiedPairs += id to sha },
        )

        val endpointOut = session.prepare()
        assertEquals(proxyEndpoint, endpointOut)
        assertEquals(1, fakeClient.requests.size)
        val sentRequest = fakeClient.requests.single()
        val sentConfig = json.decodeFromString(TsubasaCoreConfig.serializer(), sentRequest.configJson)
        assertEquals("198.51.100.77", sentConfig.host)
        assertEquals(psk1, sentConfig.psk)
        assertEquals("gen2", sentConfig.generation)
        assertEquals(listOf(44301, 44302), sentConfig.ports)

        // Opening loopback SOCKS5 alone MUST NOT trigger reportPathVerified or overlap commit
        assertEquals(0, fakeHandle.pathVerifiedCount)
        assertTrue(verifiedPairs.isEmpty())

        // Explicit end-to-end verification triggers both exactly once
        session.onPathVerified()
        session.onPathVerified()
        assertEquals(1, fakeHandle.pathVerifiedCount)
        assertEquals(listOf("asgn-1" to fakeHandle.moduleSha256), verifiedPairs)

        // Network change and telemetry stats forward cleanly
        assertTrue(session.onNetworkChanged())
        assertEquals(1, fakeHandle.networkChangedCount)
        val telemetry = requireNotNull(session.telemetrySnapshot())
        assertEquals("1.314.72-levik.1", telemetry.moduleVer)
        assertEquals("arm64-v8a", telemetry.abi)
        assertEquals(1, telemetry.hostApi)
        assertEquals("gen2", telemetry.generation)
        assertEquals("balanced-v1", telemetry.presetId)
        assertEquals(12, telemetry.fecOverheadPct)
        assertEquals(1, telemetry.lossPct)
        assertEquals(38, telemetry.rttMs)

        // Voluntary stop never penalizes candidate trial
        session.stop()
        session.stop()
        assertEquals(1, fakeHandle.stopCalls.size)
        assertEquals(true to null, fakeHandle.stopCalls.single())
    }

    @Test
    fun `falls back once from failed primary to reserve endpoint and fails closed on terminal core errors`() = runTest {
        val reserveHandle = FakeCoreSessionHandle(proxyEndpoint, usedFallback = true, fallbackReason = CoreFallbackReason.LOAD_FAILED)
        var calls = 0
        val fakeClient = FakeCoreHostClient(onStart = { req ->
            calls++
            if (calls == 1) throw CoreHostException("handshake_failed", "primary failed")
            assertEquals("asgn-reserve", req.assignmentId)
            reserveHandle
        })
        val session = TsubasaCoreNativeSession(
            config = serverConfig(
                endpoint("asgn-primary", TsubasaEndpointRole.PRIMARY, host = "198.51.100.1", secret = psk1),
                endpoint("asgn-reserve", TsubasaEndpointRole.RESERVE, host = "198.51.100.2", secret = psk2),
            ),
            environment = testEnvironment(),
            coreHostClient = fakeClient,
            clock = clock,
            wakeScope = this,
        )

        assertEquals(proxyEndpoint, session.prepare())
        assertEquals(2, calls)
        val telemetry = requireNotNull(session.telemetrySnapshot())
        assertTrue(telemetry.usedFallback)
        assertEquals("load_failed", telemetry.fallbackCode)

        // Non-voluntary stop reports normalized core failure code (preserving corehost defect classification)
        session.stopWithFailure("tsubasa_core_process_died")
        assertEquals(false to "core_process_died", reserveHandle.stopCalls.single())

        // Terminal module denial does NOT retry reserve endpoint
        var denyCalls = 0
        val deniedClient = FakeCoreHostClient(onStart = {
            denyCalls++
            throw CoreHostException("denied_by_policy", "revoked hash")
        })
        val deniedSession = TsubasaCoreNativeSession(
            config = serverConfig(
                endpoint("asgn-1", TsubasaEndpointRole.PRIMARY, host = "198.51.100.1"),
                endpoint("asgn-2", TsubasaEndpointRole.RESERVE, host = "198.51.100.2"),
            ),
            environment = testEnvironment(),
            coreHostClient = deniedClient,
            clock = clock,
            wakeScope = this,
        )
        try {
            deniedSession.prepare()
            fail("Expected TunnelEngineFailureException")
        } catch (error: TunnelEngineFailureException) {
            assertEquals("tsubasa_denied_by_policy", error.code)
        }
        assertEquals(1, denyCalls)
    }

    @Test
    fun `fails closed on DNS resolution failure and cleans up handle when cancelled during prepare`() = runTest {
        val fakeClient = FakeCoreHostClient(onStart = { FakeCoreSessionHandle(proxyEndpoint) })
        val dnsFailSession = TsubasaCoreNativeSession(
            config = serverConfig(endpoint("asgn-1", host = "unresolvable.example.net")),
            environment = testEnvironment(),
            coreHostClient = fakeClient,
            clock = clock,
            hostResolver = { _, _ -> null },
            wakeScope = this,
        )
        try {
            dnsFailSession.prepare()
            fail("Expected DNS failure")
        } catch (error: TunnelEngineFailureException) {
            assertEquals("tsubasa_dns_failed", error.code)
        }
        assertTrue(fakeClient.requests.isEmpty())

        // Cancel during prepare stops handle cleanly without leaking
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val handle = FakeCoreSessionHandle(proxyEndpoint)
        val slowClient = FakeCoreHostClient(onStart = {
            started.complete(Unit)
            gate.await()
            handle
        })
        val cancelSession = TsubasaCoreNativeSession(
            config = serverConfig(endpoint("asgn-1", host = "198.51.100.10")),
            environment = testEnvironment(),
            coreHostClient = slowClient,
            clock = clock,
            wakeScope = this,
        )
        val job = async { cancelSession.prepare() }
        started.await()
        cancelSession.stop()
        gate.complete(Unit)
        try {
            job.await()
            fail("Expected cancellation")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // Expected
        }
        assertEquals(1, handle.stopCalls.size)
        assertEquals(true to null, handle.stopCalls.single())
    }

    @Test
    fun `generation overlap falls back from quarantined staged gen3 primary directly to working gen2 primary`() = runTest {
        val gen2Handle = FakeCoreSessionHandle(proxyEndpoint, usedFallback = true, fallbackReason = CoreFallbackReason.LOAD_FAILED)
        val supportedGens = mutableSetOf("gen3", "gen2")
        val fakeClient = FakeCoreHostClient(
            stagedGenerations = setOf("gen3"),
            workingGenerations = setOf("gen2"),
            supportedGenerationsProvider = { supportedGens.toSet() },
            onStart = { req ->
                if (req.serverGeneration == "gen3") {
                    // Simulate CoreHostClient quarantining staged gen3 and throwing module_unavailable
                    supportedGens -= "gen3"
                    throw CoreHostException("module_unavailable", "staged gen3 quarantined")
                }
                assertEquals("gen2", req.serverGeneration)
                assertEquals("asgn-gen2-primary", req.assignmentId)
                gen2Handle
            },
        )
        val session = TsubasaCoreNativeSession(
            config = serverConfig(
                endpoint("asgn-gen3-primary", TsubasaEndpointRole.PRIMARY, host = "198.51.100.31", generation = "gen3", secret = psk1),
                endpoint("asgn-gen3-reserve", TsubasaEndpointRole.RESERVE, host = "198.51.100.32", generation = "gen3", secret = psk1),
                endpoint("asgn-gen2-primary", TsubasaEndpointRole.PRIMARY, host = "198.51.100.21", generation = "gen2", secret = psk2),
                endpoint("asgn-gen2-reserve", TsubasaEndpointRole.RESERVE, host = "198.51.100.22", generation = "gen2", secret = psk2),
            ),
            environment = testEnvironment(),
            coreHostClient = fakeClient,
            clock = clock,
            wakeScope = this,
        )

        assertEquals(proxyEndpoint, session.prepare())
        assertEquals(2, fakeClient.requests.size)
        assertEquals("asgn-gen3-primary", fakeClient.requests[0].assignmentId)
        assertEquals("asgn-gen2-primary", fakeClient.requests[1].assignmentId)
        // Both attempts share the same attemptId so corehost enforces single fallback per connect attempt.
        assertEquals(fakeClient.requests[0].attemptId, fakeClient.requests[1].attemptId)

        // Even when supportsEndpoint hasn't updated yet, a module defect (load_failed) skips gen3-reserve -> gen2-primary.
        val loadFailClient = FakeCoreHostClient(
            stagedGenerations = setOf("gen3"),
            workingGenerations = setOf("gen2"),
            supportedGenerationsProvider = { setOf("gen3", "gen2") },
            onStart = { req ->
                if (req.serverGeneration == "gen3") {
                    throw CoreHostException("load_failed", "dlopen failed for gen3")
                }
                assertEquals("asgn-gen2-primary", req.assignmentId)
                gen2Handle
            },
        )
        val session2 = TsubasaCoreNativeSession(
            config = serverConfig(
                endpoint("asgn-gen3-primary", TsubasaEndpointRole.PRIMARY, host = "198.51.100.31", generation = "gen3", secret = psk1),
                endpoint("asgn-gen3-reserve", TsubasaEndpointRole.RESERVE, host = "198.51.100.32", generation = "gen3", secret = psk1),
                endpoint("asgn-gen2-primary", TsubasaEndpointRole.PRIMARY, host = "198.51.100.21", generation = "gen2", secret = psk2),
                endpoint("asgn-gen2-reserve", TsubasaEndpointRole.RESERVE, host = "198.51.100.22", generation = "gen2", secret = psk2),
            ),
            environment = testEnvironment(),
            coreHostClient = loadFailClient,
            clock = clock,
            wakeScope = this,
        )
        assertEquals(proxyEndpoint, session2.prepare())
        assertEquals(listOf("asgn-gen3-primary", "asgn-gen2-primary"), loadFailClient.requests.map { it.assignmentId })
    }

    @Test
    fun `isModuleHashDenied delegates directly to CoreHostClient even when active module has lastFallbackReason NONE`() {
        val oldDeniedHash = "a".repeat(64)
        val newerActiveHash = "b".repeat(64)
        val otherAllowedHash = "d".repeat(64)
        val fakeClient = FakeCoreHostClient(
            activeSha = newerActiveHash,
            deniedHashes = setOf(oldDeniedHash),
            lifecycleState = CoreModuleLifecycleState.DYNAMIC_ACTIVE,
            lastFallbackReason = CoreFallbackReason.NONE,
            onStart = { FakeCoreSessionHandle(proxyEndpoint) },
        )
        val adapter = TsubasaTunnelEngineAdapter(
            coreHostClient = fakeClient,
            xrayRuntime = XrayRuntime(json),
        )

        assertTrue(adapter.isModuleHashDenied(oldDeniedHash))
        assertTrue(adapter.isModuleHashDenied(oldDeniedHash.uppercase()))
        assertFalse(adapter.isModuleHashDenied(newerActiveHash))
        assertFalse(adapter.isModuleHashDenied(otherAllowedHash))
    }

    @Test
    fun `About screen summary helper reflects active staged fallback and unavailable states safely`() {
        val base = CoreModuleStatus(
            moduleId = CoreModuleId.TSUBASA,
            enabled = true,
            state = CoreModuleLifecycleState.DYNAMIC_ACTIVE,
            activeVersion = "1.314.72-levik.2",
            activeBuild = "200",
            activeIsBuiltIn = false,
            stagedVersion = null,
            stagedBuild = null,
            readyForNextConnection = false,
            lastFallbackReason = CoreFallbackReason.NONE,
            backgroundDownloadsEnabled = true,
            unmeteredOnly = true,
        )
        assertEquals("active:1.314.72-levik.2", formatCoreModuleSummaryState(base))
        assertEquals(
            "ready_next_connect",
            formatCoreModuleSummaryState(base.copy(readyForNextConnection = true, stagedVersion = "1.314.72-levik.3")),
        )
        assertEquals(
            "fallback:load_failed",
            formatCoreModuleSummaryState(base.copy(lastFallbackReason = CoreFallbackReason.LOAD_FAILED)),
        )
        assertEquals(
            "disabled",
            formatCoreModuleSummaryState(base.copy(state = CoreModuleLifecycleState.DISABLED)),
        )
        assertNotNull(base.activeVersion)
    }

    @Test
    fun `transport-aware keepalive, power mode forwarding, hasActiveTurbo, and retireIdleProcesses work cleanly`() = runTest {
        // 1. Transport-aware keepalive within Host API v1 bounds (5_000..60_000 ms).
        val wifiHandle = FakeCoreSessionHandle(proxyEndpoint)
        val wifiClient = FakeCoreHostClient(onStart = { wifiHandle })
        val wifiSession = TsubasaCoreNativeSession(
            config = serverConfig(endpoint("wifi-1", host = "198.51.100.10")),
            environment = testEnvironment().copy(tsubasaTransport = TsubasaTransport.WIFI),
            coreHostClient = wifiClient,
            clock = clock,
            wakeScope = this,
        )
        wifiSession.prepare()
        val wifiCfg = json.decodeFromString(TsubasaCoreConfig.serializer(), wifiClient.requests.single().configJson)
        assertEquals(TsubasaCoreConfig.WIFI_KEEPALIVE_MS, wifiCfg.keepaliveMs)
        assertEquals(45_000, wifiCfg.keepaliveMs)

        val cellHandle = FakeCoreSessionHandle(proxyEndpoint)
        val cellClient = FakeCoreHostClient(onStart = { cellHandle })
        val cellSession = TsubasaCoreNativeSession(
            config = serverConfig(endpoint("cell-1", host = "198.51.100.11")),
            environment = testEnvironment().copy(tsubasaTransport = TsubasaTransport.MOBILE),
            coreHostClient = cellClient,
            clock = clock,
            wakeScope = this,
        )
        cellSession.prepare()
        val cellCfg = json.decodeFromString(TsubasaCoreConfig.serializer(), cellClient.requests.single().configJson)
        assertEquals(TsubasaCoreConfig.CELLULAR_KEEPALIVE_MS, cellCfg.keepaliveMs)
        assertEquals(30_000, cellCfg.keepaliveMs)

        // 2. Power mode bitmask mapping, deduplication, and ordered delivery.
        assertEquals(
            CorePowerMode.POWER_INTERACTIVE,
            CorePowerMode.flags(interactive = true, deviceIdle = false, powerSave = false, primaryCellular = false),
        )
        assertEquals(
            CorePowerMode.POWER_SCREEN_OFF or CorePowerMode.POWER_DOZE_OR_SAVER or CorePowerMode.POWER_PRIMARY_CELL,
            CorePowerMode.flags(interactive = false, deviceIdle = true, powerSave = false, primaryCellular = true),
        )
        wifiSession.onPowerStateChanged(interactive = false, deviceIdle = false, powerSave = false, primaryCellular = false)
        runCurrent()
        // Duplicate state must not fire another IPC.
        wifiSession.onPowerStateChanged(interactive = false, deviceIdle = false, powerSave = false, primaryCellular = false)
        runCurrent()
        wifiSession.onPowerStateChanged(interactive = false, deviceIdle = false, powerSave = true, primaryCellular = true)
        runCurrent()
        assertEquals(
            listOf(
                CorePowerMode.POWER_SCREEN_OFF,
                CorePowerMode.POWER_SCREEN_OFF or CorePowerMode.POWER_DOZE_OR_SAVER or CorePowerMode.POWER_PRIMARY_CELL,
            ),
            wifiHandle.powerModes,
        )

        // 3. hasActiveTurbo reflects live handle state and clears on stop.
        assertFalse(wifiSession.hasActiveTurbo())
        wifiHandle.turboActiveFlag = true
        assertTrue(wifiSession.hasActiveTurbo())
        wifiSession.stop()
        assertFalse(wifiSession.hasActiveTurbo())
        cellSession.stop()

        // 4. Adapter retireIdleProcesses delegates to CoreHostClient.retireIdleSlots.
        val adapter = TsubasaTunnelEngineAdapter(
            coreHostClient = wifiClient,
            xrayRuntime = XrayRuntime(json),
            clock = clock,
            wakeScope = this,
        )
        assertEquals(0, wifiClient.retireIdleSlotsCalls)
        adapter.retireIdleProcesses()
        assertEquals(1, wifiClient.retireIdleSlotsCalls)
    }

    private class FakeCoreSessionHandle(
        override val proxyEndpoint: LocalProxyEndpoint,
        override val usedFallback: Boolean = false,
        override val fallbackReason: CoreFallbackReason = CoreFallbackReason.NONE,
    ) : CoreSessionHandle {
        override val sessionId: String = "sess-1"
        override val moduleId: CoreModuleId = CoreModuleId.TSUBASA
        override val moduleSha256: String = "c".repeat(64)
        override val moduleBuild: String = "levik-1"
        override val moduleVersion: String = "1.314.72-levik.1"
        override val abi: String = "arm64-v8a"
        override val hostApiVersion: Int = 1
        override val isCandidateTrial: Boolean = false

        var pathVerifiedCount = 0
        var networkChangedCount = 0
        var wakeCount = 0
        var turboActiveFlag = false
        val powerModes = mutableListOf<Int>()
        val stopCalls = mutableListOf<Pair<Boolean, String?>>()

        override val isTurboActive: Boolean
            get() = turboActiveFlag

        override fun reportPathVerified() { pathVerifiedCount++ }
        override suspend fun notifyNetworkChanged(): Boolean { networkChangedCount++; return true }
        override suspend fun notifyWake(): Boolean { wakeCount++; return true }
        override suspend fun setPowerMode(modeFlags: Int): Boolean {
            powerModes += modeFlags
            return true
        }
        override suspend fun stats(): CoreSessionStats = CoreSessionStats(
            rxBytes = 1024,
            txBytes = 512,
            activeStreams = 2,
            uptimeMs = 5_000,
            connected = true,
            moduleBuild = moduleBuild,
            moduleSha256 = moduleSha256,
            fecOverheadPct = 12,
            lossPct = 1,
            rttMs = 38,
        )
        override fun stop(voluntary: Boolean, failureCode: String?) {
            stopCalls += voluntary to failureCode
        }
    }

    private class FakeCoreHostClient(
        private val onStart: suspend (CoreSessionRequest) -> CoreSessionHandle,
        private val workingGenerations: Set<String> = setOf("gen2"),
        private val stagedGenerations: Set<String> = emptySet(),
        private val supportedGenerationsProvider: () -> Set<String> = { workingGenerations + stagedGenerations },
        private val activeSha: String = "c".repeat(64),
        private val deniedHashes: Set<String> = emptySet(),
        private val lifecycleState: CoreModuleLifecycleState = CoreModuleLifecycleState.BUILT_IN_ACTIVE,
        private val lastFallbackReason: CoreFallbackReason = CoreFallbackReason.NONE,
    ) : CoreHostClient {
        val requests = mutableListOf<CoreSessionRequest>()
        var retireIdleSlotsCalls = 0
        private var bgEnabled = true
        private var unmetered = true
        private val statusFlow = MutableStateFlow(
            CoreModuleStatus(
                moduleId = CoreModuleId.TSUBASA,
                enabled = true,
                state = lifecycleState,
                activeVersion = "1.314.72-levik.1",
                activeBuild = "1",
                activeIsBuiltIn = lifecycleState == CoreModuleLifecycleState.BUILT_IN_ACTIVE,
                stagedVersion = null,
                stagedBuild = null,
                readyForNextConnection = false,
                lastFallbackReason = lastFallbackReason,
                backgroundDownloadsEnabled = true,
                unmeteredOnly = true,
            ),
        )

        override fun capabilities(moduleId: CoreModuleId): CoreModuleCapabilities = CoreModuleCapabilities(
            moduleId = moduleId,
            enabled = true,
            hostApiVersion = 1,
            supportedConfigSchemas = setOf(1),
            workingGenerations = workingGenerations,
            fallbackGenerations = emptySet(),
            advertisedGenerations = (workingGenerations + stagedGenerations).toList(),
            capabilities = setOf("streams", "datagrams"),
            hasRunnableModule = true,
            activeModuleSha256 = activeSha,
            stagedCandidateSha256 = if (stagedGenerations.isNotEmpty()) "e".repeat(64) else null,
            stagedCandidateGenerations = stagedGenerations,
        )

        override fun isModuleSupported(moduleId: CoreModuleId): Boolean = true
        override fun supportsEndpoint(moduleId: CoreModuleId, generation: String, requiredCapabilities: Set<String>): Boolean =
            generation in supportedGenerationsProvider() && requiredCapabilities.all { it in setOf("streams", "datagrams") }
        override fun isModuleHashDenied(moduleId: CoreModuleId, sha256: String): Boolean =
            sha256.trim().lowercase() in deniedHashes
        override suspend fun startSession(request: CoreSessionRequest): CoreSessionHandle {
            requests += request
            return onStart(request)
        }
        override fun observeStatus(moduleId: CoreModuleId): StateFlow<CoreModuleStatus> = statusFlow
        override fun currentStatus(moduleId: CoreModuleId): CoreModuleStatus = statusFlow.value
        override fun setBackgroundDownloadsEnabled(enabled: Boolean) { bgEnabled = enabled }
        override fun isBackgroundDownloadsEnabled(): Boolean = bgEnabled
        override fun setUnmeteredOnly(unmeteredOnly: Boolean) { unmetered = unmeteredOnly }
        override fun isUnmeteredOnly(): Boolean = unmetered
        override fun setRemoteCoreUpdatesEnabled(enabled: Boolean) = Unit
        override fun notifyCatalogRevisionHint(moduleId: CoreModuleId, revision: Long?) = Unit
        override fun retireIdleSlots() { retireIdleSlotsCalls++ }
    }
}
