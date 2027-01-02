package com.leviknet.vpn.corehost

import com.leviknet.vpn.vpn.TsubasaSecondaryPath
import com.leviknet.vpn.vpn.TsubasaTransport
import com.leviknet.vpn.vpn.LocalProxyEndpoint
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CoreHostLifecycleAndExperimentATest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
    }

    private val rootKp = CoreHostTestFixtures.generateP256KeyPair()
    private val ptrKp = CoreHostTestFixtures.generateP256KeyPair()
    private val relKp = CoreHostTestFixtures.generateP256KeyPair()

    private class FakePreferences(
        override var backgroundDownloadsEnabled: Boolean = true,
        override var unmeteredOnly: Boolean = true,
        override val rolloutBucket: Int = 10,
        var networkAllowed: Boolean = true,
    ) : CoreUpdatePreferenceStore {
        override var lastHintTriggerEpochMs: Long = 0L
        override fun allowBackgroundDownloadOnCurrentNetwork(): Boolean =
            backgroundDownloadsEnabled && networkAllowed
    }

    private class InMemoryChannelTransport : CoreChannelTransport {
        val files = mutableMapOf<String, ByteArray>()

        override fun fetchBytes(relativePath: String, maxBytes: Int): ByteArray =
            files[relativePath] ?: throw IOException("Missing path: $relativePath")

        override fun <T> streamBinary(
            relativePath: String,
            expectedSize: Long,
            consumer: (InputStream) -> T,
        ): T {
            val data = files[relativePath] ?: throw IOException("Missing binary: $relativePath")
            return consumer(ByteArrayInputStream(data))
        }
    }

    private data class ModuleBehavior(
        val build: String,
        val marker: String,
        val upstreamVersion: String = "314.72",
        val selfTestOk: Boolean = true,
        val startErrorCode: String? = null,
        val invokeProtectOnStart: Boolean = true,
    )

    private class FakeSlotConnector(
        private val behaviorsBySha: MutableMap<String, ModuleBehavior>,
    ) : CoreHostSlotConnector {
        private val pidCounter = AtomicInteger(2000)
        private val portCounter = AtomicInteger(41000)
        val bindHistory = CopyOnWriteArrayList<Pair<CoreProcessSlotId, Int>>()
        val shutdownHistory = CopyOnWriteArrayList<Pair<CoreProcessSlotId, Int>>()
        val probeCalls = CopyOnWriteArrayList<String>()
        val protectCallbacksFired = AtomicInteger(0)
        val activeConnections = CopyOnWriteArrayList<FakeSlotConnection>()

        override suspend fun bindSlot(slotId: CoreProcessSlotId, timeoutMs: Long): CoreHostSlotConnection {
            val pid = pidCounter.incrementAndGet()
            bindHistory += slotId to pid
            val conn = FakeSlotConnection(slotId, pid, portCounter, behaviorsBySha, probeCalls, shutdownHistory, protectCallbacksFired)
            activeConnections += conn
            return conn
        }
    }

    private class FakeSlotConnection(
        override val slotId: CoreProcessSlotId,
        override val hostPid: Int,
        private val portCounter: AtomicInteger,
        private val behaviorsBySha: Map<String, ModuleBehavior>,
        private val probeCalls: CopyOnWriteArrayList<String>,
        private val shutdownHistory: CopyOnWriteArrayList<Pair<CoreProcessSlotId, Int>>,
        private val protectCallbacksFired: AtomicInteger,
    ) : CoreHostSlotConnection {
        private val alive = AtomicBoolean(true)
        override var loadedModuleSha256: String? = null
            private set
        override val isAlive: Boolean
            get() = alive.get()

        var lastProtectCallback: ((FileDescriptor) -> Boolean)? = null
        var lastTerminalCallback: ((String) -> Unit)? = null
        var networkChangedCount = 0
        var wakeCount = 0
        var stoppedSessions = mutableListOf<String>()
        var rxCounter = AtomicLong(1024L)

        override suspend fun describeAndSelfTest(
            moduleId: CoreModuleId,
            libraryPath: String,
            expectedSha256: String,
            hostApiVersion: Int,
        ): HostProbeOutcome {
            if (loadedModuleSha256 != null && loadedModuleSha256 != expectedSha256) {
                throw CoreHostException("core_process_reload_required", "Cannot unload Go runtime in-place")
            }
            loadedModuleSha256 = expectedSha256
            probeCalls += "${slotId.processSuffix}:$expectedSha256"
            val behavior = behaviorsBySha[expectedSha256]
                ?: throw CoreHostException("core_dlopen_failed", "Unknown test module")
            if (!behavior.selfTestOk) {
                throw CoreHostException("self_test_failed", "Candidate selfTest failed")
            }
            return HostProbeOutcome(
                describe = NativeDescribeInfo(
                    hostApi = 1,
                    moduleId = moduleId.wireId,
                    levikBuild = behavior.build,
                    buildMarker = behavior.marker,
                    upstreamVersion = behavior.upstreamVersion,
                    supportedConfigSchemas = listOf(1),
                    supportedGenerations = listOf("gen2"),
                    capabilities = listOf("streams", "datagrams"),
                    selfTestSignature = "sig-${behavior.marker}",
                ),
                selfTest = NativeSelfTestOutput(
                    ok = true,
                    moduleId = moduleId.wireId,
                    levikBuild = behavior.build,
                    buildMarker = behavior.marker,
                    selfTestSignature = "sig-${behavior.marker}",
                ),
            )
        }

        override suspend fun startSession(
            sessionId: String,
            moduleId: CoreModuleId,
            libraryPath: String,
            expectedSha256: String,
            hostApiVersion: Int,
            configSchema: Int,
            configJson: String,
            protectAndBind: (FileDescriptor) -> Boolean,
            primaryTransport: TsubasaTransport,
            alternatePath: TsubasaSecondaryPath?,
            onTerminalFailure: (String) -> Unit,
        ): HostStartOutcome {
            if (loadedModuleSha256 != null && loadedModuleSha256 != expectedSha256) {
                throw CoreHostException("core_process_reload_required", "Cannot unload Go runtime in-place")
            }
            loadedModuleSha256 = expectedSha256
            lastProtectCallback = protectAndBind
            lastTerminalCallback = onTerminalFailure
            val behavior = behaviorsBySha[expectedSha256]
                ?: throw CoreHostException("core_dlopen_failed", "Unknown test module")
            if (behavior.startErrorCode != null) {
                throw CoreHostException(behavior.startErrorCode, "Simulated start error")
            }
            if (behavior.invokeProtectOnStart) {
                val ok = protectAndBind(FileDescriptor())
                if (!ok) throw CoreHostException("protect_failed", "protectAndBind returned false")
                protectCallbacksFired.incrementAndGet()
            }
            val port = portCounter.incrementAndGet()
            return HostStartOutcome(
                proxyEndpoint = LocalProxyEndpoint(
                    address = "127.0.0.1",
                    port = port,
                    username = "user_${behavior.marker}_1234567890",
                    password = "pass_${behavior.marker}_1234567890123456789012345678",
                ),
                moduleBuild = behavior.build,
                upstreamVersion = behavior.upstreamVersion,
            )
        }

        override suspend fun getStats(sessionId: String): NativeStatsOutput {
            val rx = rxCounter.addAndGet(512L)
            return NativeStatsOutput(
                state = "running",
                connected = true,
                uptimeMs = 10_000L,
                rxBytes = rx,
                txBytes = 2048L,
                activeStreams = 2,
                lastRttMs = 42,
                lossPct = 1.0,
                fecOverheadPct = 12,
            )
        }

        override suspend fun notifyNetworkChanged(sessionId: String): Boolean {
            networkChangedCount++
            return true
        }

        override suspend fun notifyWake(sessionId: String): Boolean {
            wakeCount++
            return true
        }

        override suspend fun stopSession(sessionId: String): Boolean {
            stoppedSessions += sessionId
            return true
        }

        override suspend fun shutdownAndAwaitExit(timeoutMs: Long): Boolean {
            if (alive.compareAndSet(true, false)) {
                shutdownHistory += slotId to hostPid
            }
            return true
        }

        override fun unbind() {
            alive.set(false)
        }
    }

    private fun validConfigJson(sessionId: String = "s-1"): String = TsubasaCoreConfig(
        sessionId = sessionId,
        generation = "gen2",
        host = "198.51.100.10",
        ports = listOf(44301),
        psk = CoreHostTestFixtures.TEST_PSK,
        presetId = "balanced-v1",
    ).toValidatedJson()

    private fun publishSignedRelease(
        transport: InMemoryChannelTransport,
        releaseNumber: Long,
        elfBytes: ByteArray,
        levikBuild: String,
        nowSec: Long,
        deniedHashes: List<String> = emptyList(),
        apkMin: Int = 120,
        apkMax: Int = 150,
    ): String {
        val sha = CoreManifestVerifier.sha256Hex(elfBytes)
        val binPath = "stable/tsubasa/arm64-v8a/$sha.so"
        val manifestPath = "stable/tsubasa/manifests/rel-$releaseNumber.json"
        val manifest = CoreModuleManifest(
            formatVersion = 1,
            moduleId = "tsubasa",
            levikBuild = levikBuild,
            upstreamVersion = "314.72",
            compatibleApkMinCode = apkMin,
            compatibleApkMaxCode = apkMax,
            hostApi = 1,
            configSchemas = listOf(1),
            serverGenerations = listOf("gen2"),
            requiredCapabilities = listOf("streams", "datagrams"),
            artifacts = mapOf(
                "arm64-v8a" to CoreAbiArtifact(
                    abi = "arm64-v8a",
                    minApi = 26,
                    size = elfBytes.size.toLong(),
                    sha256 = sha,
                    relativePath = binPath,
                    libraryFileName = "liblevik_core_tsubasa.so",
                ),
            ),
        )
        val mBytes = json.encodeToString(manifest).toByteArray()
        val mSig = CoreHostTestFixtures.signEnvelope("rel-1", relKp.private, mBytes)

        val pointer = CoreChannelPointer(
            formatVersion = 1,
            packageId = CoreHostTestFixtures.TEST_PACKAGE,
            distribution = "direct",
            moduleId = "tsubasa",
            channel = "stable",
            releaseNumber = releaseNumber,
            issuedAtEpochSeconds = nowSec - 60,
            expiresAtEpochSeconds = nowSec + 86_400,
            manifestSha256 = CoreManifestVerifier.sha256Hex(mBytes),
            manifestRelativePath = manifestPath,
            manifestSignerKeyId = "rel-1",
            rolloutPercentage = 100,
            deniedHashes = deniedHashes,
        )
        val pBytes = json.encodeToString(pointer).toByteArray()
        val pSig = CoreHostTestFixtures.signEnvelope("ptr-1", ptrKp.private, pBytes)

        transport.files[binPath] = elfBytes
        transport.files[manifestPath] = mBytes
        transport.files["$manifestPath.sig"] = mSig
        transport.files["stable/tsubasa/pointer.json"] = pBytes
        transport.files["stable/tsubasa/pointer.json.sig"] = pSig
        return sha
    }

    @Test
    fun `Experiment A - live session A uninterrupted during B download and probe, promotes B after 60s, quarantines bad B2, rolls back A-B-A`() = runTest {
        val nowSec = 1_800_000_000L
        val nowMs = AtomicLong(nowSec * 1000L)
        val rootDir = tempFolder.newFolder("expA-root")
        val nativeDir = tempFolder.newFolder("expA-native")

        // Build distinct ELF A (built-in) and B (signed dynamic update) and bad B2 (crashes on start)
        val elfA = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "tsubasa-build-A")
        val shaA = CoreManifestVerifier.sha256Hex(elfA)
        File(nativeDir, "liblevik_core_tsubasa.so").writeBytes(elfA)

        val elfB = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "tsubasa-build-B")
        val shaB = CoreManifestVerifier.sha256Hex(elfB)
        assertNotEquals(shaA, shaB)

        val elfBadB2 = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "tsubasa-build-BAD-B2")
        val shaBadB2 = CoreManifestVerifier.sha256Hex(elfBadB2)

        val behaviors = mutableMapOf(
            shaA to ModuleBehavior(build = "314.72-A", marker = "A"),
            shaB to ModuleBehavior(build = "314.72-B", marker = "B"),
            shaBadB2 to ModuleBehavior(build = "314.72-BAD", marker = "BAD", startErrorCode = "core_start_crashed"),
        )

        val keyRing = CoreTrustedKeyRing(
            primaryRoot = CoreRootKey("root-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(rootKp)),
            initialReleaseKeys = listOf(
                CorePublicKeyEntry("ptr-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(ptrKp), roles = setOf(CoreKeyRole.CHANNEL_POINTER), notBeforeEpochSeconds = nowSec - 3600, notAfterEpochSeconds = nowSec + 86_400),
                CorePublicKeyEntry("rel-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(relKp), roles = setOf(CoreKeyRole.MANIFEST_RELEASE), notBeforeEpochSeconds = nowSec - 3600, notAfterEpochSeconds = nowSec + 86_400),
            ),
        )
        val store = CoreStore(rootDir, usableSpaceProvider = { 512L * 1024 * 1024 })
        val journal = CoreLaunchJournal(File(rootDir, "journal/tsubasa.json"), CoreModuleId.TSUBASA)
        val builtInA = StoredModuleEntry(
            moduleId = "tsubasa",
            abi = "arm64-v8a",
            sha256 = shaA,
            size = elfA.size.toLong(),
            libraryFileName = "liblevik_core_tsubasa.so",
            levikBuild = "314.72-A",
            upstreamVersion = "314.72",
            hostApi = 1,
            configSchemas = listOf(1),
            serverGenerations = listOf("gen2"),
            requiredCapabilities = listOf("streams", "datagrams"),
            compatibleApkMinCode = 130,
            compatibleApkMaxCode = 130,
            minApi = 26,
            releaseNumber = 0L,
            isBuiltIn = true,
        )
        val selector = CoreVersionSelector(CoreModuleId.TSUBASA, journal, { builtInA }, apkVersionCode = 130, apiLevel = 34, abi = "arm64-v8a", nowMs = nowMs::get)
        val connector = FakeSlotConnector(behaviors)
        val slotPool = CoreProcessSlotPool(connector) { false }
        val prefs = FakePreferences()
        val transport = InMemoryChannelTransport()
        val verifier = CoreManifestVerifier(keyRing, CoreHostTestFixtures.TEST_PACKAGE, CoreModuleId.TSUBASA, "stable", 130, 34, "arm64-v8a", 10)
        val updateEngine = CoreUpdateEngine(CoreModuleId.TSUBASA, "stable", verifier, keyRing, transport, store, journal, selector, slotPool, prefs, nowMs = nowMs::get)

        val hints = mutableListOf<Long>()
        val updates = mutableListOf<String>()
        val controller = CoreHostController(
            onHintSchedule = { _, revision -> hints += revision },
            onUpdate = { updates += it.status },
            featureConfig = CoreHostFeatureConfig(
                tsubasaHostEnabled = true,
                tuicDynamicHostEnabled = false,
                trustTunnelDynamicHostEnabled = false,
                remoteCoreUpdatesEnabled = false, // Defaults OFF ("Пока без OTA")
                stabilityPromotionMs = 60_000L,
            ),
            store = store,
            slotPool = slotPool,
            preferences = prefs,
            journals = mapOf(CoreModuleId.TSUBASA to journal),
            selectors = mapOf(CoreModuleId.TSUBASA to selector),
            updateEngines = mapOf(CoreModuleId.TSUBASA to updateEngine),
            builtInNativeLibraryDir = nativeDir,
            apkVersionCode = 130,
            apiLevel = 34,
            abi = "arm64-v8a",
            scope = this,
            nowMs = nowMs::get,
        )

        // Verify disabled-by-default OTA gate ("Пока без OTA") and Section 7 disabled TUIC/TrustTunnel
        assertEquals(CoreSyncOutcome.Disabled, controller.syncEnabledModulesInBackground()[CoreModuleId.TSUBASA])
        assertFalse(controller.capabilities(CoreModuleId.TUIC).enabled)
        assertFalse(controller.capabilities(CoreModuleId.TRUSTTUNNEL).enabled)
        assertEquals(
            "module_disabled",
            runCatching {
                controller.startSession(
                    CoreSessionRequest(
                        moduleId = CoreModuleId.TUIC,
                        attemptId = "tuic-disabled",
                        configJson = "{}",
                        serverGeneration = "tuic-v5",
                        protectAndBind = { true },
                    ),
                )
            }.exceptionOrNull().let { (it as CoreHostException).code },
        )

        // Step 1: Start active session 1 on built-in A
        val sessionA = controller.startSession(
            CoreSessionRequest(
                attemptId = "attempt-1",
                configJson = validConfigJson("s-1"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                assignmentId = "asgn-1",
                protectAndBind = { true },
            ),
        )
        assertEquals(shaA, sessionA.moduleSha256)
        assertEquals("314.72-A", sessionA.moduleBuild)
        assertFalse(sessionA.isCandidateTrial)
        assertEquals("builtin", sessionA.moduleSource)
        assertEquals(0L, sessionA.moduleRevision)
        assertEquals("remote_disabled", sessionA.update?.reason)
        assertEquals(1, connector.protectCallbacksFired.get())
        val statsA1 = sessionA.stats()!!
        assertEquals(12, statsA1.fecOverheadPct)
        assertEquals(42, statsA1.rttMs)
        val pidSlotA = connector.bindHistory.first().second

        // Step 2: While session A is LIVE, enable remote updates in test & sync signed release B!
        controller.setRemoteCoreUpdatesEnabled(true)
        publishSignedRelease(transport, releaseNumber = 2L, elfBytes = elfB, levikBuild = "314.72-B", nowSec = nowSec)
        assertEquals(listOf(0L), hints)
        prefs.networkAllowed = false
        assertTrue(controller.syncEnabledModulesInBackground().getValue(CoreModuleId.TSUBASA).retryable())
        assertEquals("network_policy", sessionA.update?.reason)
        prefs.networkAllowed = true
        // Accepting the signed pointer alone must not suppress a second hint after a transient binary failure.
        val binaryPath = transport.files.entries.single { it.value === elfB }.key
        transport.files.remove(binaryPath)
        val missing = controller.syncEnabledModulesInBackground().getValue(CoreModuleId.TSUBASA)
        assertTrue(missing.retryable())
        assertEquals("binary_fetch_failed", sessionA.update?.reason)
        assertEquals(2L, journal.snapshot().maxAcceptedReleaseNumber)
        controller.notifyCatalogRevisionHint(CoreModuleId.TSUBASA, 2L)
        assertEquals(listOf(0L, 2L), hints)
        transport.files[binaryPath] = elfB
        val syncB = controller.syncEnabledModulesInBackground(fromHint = true)[CoreModuleId.TSUBASA]
        assertEquals(listOf("checking", "downloaded", "probed"), updates.takeLast(3))
        controller.notifyCatalogRevisionHint(CoreModuleId.TSUBASA, 2L)
        assertEquals(listOf(0L, 2L), hints)
        assertEquals("awaiting_connection", sessionA.update?.reason)
        assertTrue("Expected B staged & probed, got $syncB", syncB is CoreSyncOutcome.StagedAndProbed)

        // Confirm B was probed in isolated :core_probe and session A was NEVER interrupted!
        assertTrue(connector.probeCalls.any { it == ":core_probe:$shaB" })
        val statsA2 = sessionA.stats()!!
        assertTrue("Active session A must keep streaming uninterrupted", statsA2.rxBytes > statsA1.rxBytes)
        assertTrue("Slot A process must NOT be shut down during background B update", connector.shutdownHistory.none { it.second == pidSlotA })
        val statusReady = controller.currentStatus(CoreModuleId.TSUBASA)
        assertTrue(statusReady.readyForNextConnection)
        assertEquals(CoreModuleLifecycleState.READY_FOR_NEXT_CONNECT, statusReady.state)
        assertEquals("314.72-B", statusReady.stagedBuild)
        assertEquals("314.72-A", statusReady.activeBuild)

        // Step 3: Cleanly stop session A (late callbacks must now be rejected!)
        val connA = connector.activeConnections.first { it.hostPid == pidSlotA }
        sessionA.stop(voluntary = true)
        advanceUntilIdle()
        assertFalse("Late protectAndBind after stop MUST return false", connA.lastProtectCallback!!.invoke(FileDescriptor()))

        // Step 4: Reconnect (same APK versionCode 130!) -> uses standby slot (never unloads Go in-place) & loads B!
        val sessionBShort = controller.startSession(
            CoreSessionRequest(
                attemptId = "attempt-2",
                configJson = validConfigJson("s-2"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        assertEquals(shaB, sessionBShort.moduleSha256)
        assertEquals("314.72-B", sessionBShort.moduleBuild)
        assertTrue(sessionBShort.isCandidateTrial)
        assertEquals("downloaded", sessionBShort.moduleSource)
        assertEquals(2L, sessionBShort.moduleRevision)
        assertEquals("trial", sessionBShort.update?.status)
        assertEquals("awaiting_verification", sessionBShort.update?.reason)

        // Voluntary short disconnect after 10s MUST NOT penalize or promote B!
        sessionBShort.reportPathVerified()
        advanceTimeBy(10_000L)
        sessionBShort.stop(voluntary = true)
        assertEquals("probed", updates.last())
        advanceUntilIdle()
        assertEquals(CoreModuleLifecycleState.READY_FOR_NEXT_CONNECT, controller.currentStatus(CoreModuleId.TSUBASA).state)
        assertTrue(journal.snapshot().quarantinedHashes.isEmpty())

        // Step 5: Reconnect on B, verify path, and stay stable for 60s -> B is promoted!
        val sessionBStable = controller.startSession(
            CoreSessionRequest(
                attemptId = "attempt-3",
                configJson = validConfigJson("s-3"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        assertEquals(shaB, sessionBStable.moduleSha256)
        assertTrue(sessionBStable.isCandidateTrial)
        assertTrue(sessionBStable.notifyNetworkChanged())
        assertTrue(sessionBStable.notifyWake())
        sessionBStable.reportPathVerified()
        advanceTimeBy(60_001L)
        advanceUntilIdle()
        assertEquals(shaB, journal.snapshot().activeEntry?.sha256)
        assertEquals(CoreModuleLifecycleState.DYNAMIC_ACTIVE, controller.currentStatus(CoreModuleId.TSUBASA).state)
        assertEquals("activated", sessionBStable.update?.status)
        sessionBStable.stop(voluntary = true)
        advanceUntilIdle()

        // Step 6: Bad update B2 passes selfTest in probe, then crashes on real start() ->
        // automatic single fallback per attempt recovers to working B WITHOUT dialog!
        publishSignedRelease(transport, releaseNumber = 3L, elfBytes = elfBadB2, levikBuild = "314.72-BAD", nowSec = nowSec)
        val syncBad = controller.syncEnabledModulesInBackground()[CoreModuleId.TSUBASA]
        assertTrue(syncBad is CoreSyncOutcome.StagedAndProbed)

        val recoveredSession = controller.startSession(
            CoreSessionRequest(
                attemptId = "attempt-4",
                configJson = validConfigJson("s-4"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        assertEquals(shaB, recoveredSession.moduleSha256)
        assertTrue(recoveredSession.usedFallback)
        assertEquals("fallback", recoveredSession.update?.status)
        assertEquals("crashed", recoveredSession.update?.reason)
        assertEquals(2L, recoveredSession.moduleRevision)
        assertEquals(3L, recoveredSession.update?.catalogRevision)
        assertEquals(CoreFallbackReason.CRASHED, recoveredSession.fallbackReason)
        assertTrue(shaBadB2 in journal.snapshot().quarantinedHashes)
        recoveredSession.stop(voluntary = true)
        advanceUntilIdle()

        // Step 7: Signed rollback A -> B -> A via HIGHER releaseNumber = 4 referencing A!
        publishSignedRelease(transport, releaseNumber = 4L, elfBytes = elfA, levikBuild = "314.72-A", nowSec = nowSec)
        val syncRollback = controller.syncEnabledModulesInBackground()[CoreModuleId.TSUBASA]
        assertTrue(syncRollback is CoreSyncOutcome.StagedAndProbed)
        assertEquals(4L, journal.snapshot().maxAcceptedReleaseNumber)

        val sessionRolledBackA = controller.startSession(
            CoreSessionRequest(
                attemptId = "attempt-5",
                configJson = validConfigJson("s-5"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        assertEquals(shaA, sessionRolledBackA.moduleSha256)
        assertEquals("314.72-A", sessionRolledBackA.moduleBuild)
        sessionRolledBackA.reportPathVerified()
        advanceTimeBy(60_001L)
        advanceUntilIdle()
        assertEquals(shaA, journal.snapshot().activeEntry?.sha256)
        assertEquals(shaB, journal.snapshot().previousWorkingEntry?.sha256)
        sessionRolledBackA.stop(voluntary = true)
        advanceUntilIdle()
    }

    @Test
    fun `handles reboot journal recovery, denylist overriding built-in, APK upgrade refilter, and low-RAM probe deferral`() = runTest {
        val nowSec = 1_800_000_000L
        val rootDir = tempFolder.newFolder("edge-root")
        val nativeDir = tempFolder.newFolder("edge-native")

        val elfA = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "builtin-A")
        val shaA = CoreManifestVerifier.sha256Hex(elfA)
        File(nativeDir, "liblevik_core_tsubasa.so").writeBytes(elfA)

        val elfB = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "cand-B")
        val shaB = CoreManifestVerifier.sha256Hex(elfB)

        val elfCrash = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "cand-CRASH")
        val shaCrash = CoreManifestVerifier.sha256Hex(elfCrash)

        // 1. Reboot journal recovery: simulate power loss mid-START of candidate C
        val journalFile = File(rootDir, "journal/tsubasa.json")
        val crashJournal = CoreLaunchJournal(journalFile, CoreModuleId.TSUBASA)
        val candEntry = StoredModuleEntry("tsubasa", "arm64-v8a", shaCrash, elfCrash.size.toLong(), "liblevik_core_tsubasa.so", "bad-1", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 120, 140, 26, 2L)
        crashJournal.update {
            it.copy(
                stagedCandidate = StagedCandidateEntry(candEntry, CandidateStage.TRIAL, nowSec * 1000L),
                inFlightLaunch = InFlightLaunchRecord("s-crash", shaCrash, isCandidate = true, LaunchPhase.START, nowSec * 1000L),
            )
        }
        // Re-open journal simulating reboot -> recoverOnStartup quarantines crashed candidate
        val rebootedJournal = CoreLaunchJournal(journalFile, CoreModuleId.TSUBASA)
        rebootedJournal.recoverOnStartup(nowSec * 1000L + 5000L)
        assertTrue(shaCrash in rebootedJournal.snapshot().quarantinedHashes)
        assertEquals(null, rebootedJournal.snapshot().stagedCandidate)
        assertEquals(null, rebootedJournal.snapshot().inFlightLaunch)

        // 2. APK upgrade re-filter drops modules whose compatibleApkMaxCode < newApkVersionCode
        val oldActive = StoredModuleEntry("tsubasa", "arm64-v8a", shaB, elfB.size.toLong(), "liblevik_core_tsubasa.so", "old-b", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 120, 130, 26, 1L)
        rebootedJournal.update { it.copy(lastApkVersionCode = 130, activeEntry = oldActive) }
        rebootedJournal.refilterForApk(apkVersionCode = 131, apiLevel = 34, abi = "arm64-v8a")
        assertEquals(null, rebootedJournal.snapshot().activeEntry)
        assertEquals(CoreFallbackReason.INCOMPATIBLE_WITH_APK.code, rebootedJournal.snapshot().lastFallbackReasonCode)

        // 3. Low-RAM memory-class check defers :core_probe while primary VPN session is active
        val keyRing = CoreTrustedKeyRing(
            primaryRoot = CoreRootKey("root-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(rootKp)),
            initialReleaseKeys = listOf(
                CorePublicKeyEntry("ptr-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(ptrKp), roles = setOf(CoreKeyRole.CHANNEL_POINTER), notBeforeEpochSeconds = nowSec - 3600, notAfterEpochSeconds = nowSec + 86_400),
                CorePublicKeyEntry("rel-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(relKp), roles = setOf(CoreKeyRole.MANIFEST_RELEASE), notBeforeEpochSeconds = nowSec - 3600, notAfterEpochSeconds = nowSec + 86_400),
            ),
        )
        val builtInA = StoredModuleEntry("tsubasa", "arm64-v8a", shaA, elfA.size.toLong(), "liblevik_core_tsubasa.so", "builtin-A", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 131, 131, 26, 0L, isBuiltIn = true)
        val store = CoreStore(rootDir, usableSpaceProvider = { 512L * 1024 * 1024 })
        val selector = CoreVersionSelector(CoreModuleId.TSUBASA, rebootedJournal, { builtInA }, 131, 34, "arm64-v8a")
        val connector = FakeSlotConnector(
            mutableMapOf(
                shaA to ModuleBehavior("builtin-A", "A"),
                shaB to ModuleBehavior("314.72-B", "B"),
            ),
        )
        val lowRamPool = CoreProcessSlotPool(connector) { true } // Low-RAM device!
        val prefs = FakePreferences()
        val transport = InMemoryChannelTransport()
        val verifier = CoreManifestVerifier(keyRing, CoreHostTestFixtures.TEST_PACKAGE, CoreModuleId.TSUBASA, "stable", 131, 34, "arm64-v8a", 10)
        val engine = CoreUpdateEngine(CoreModuleId.TSUBASA, "stable", verifier, keyRing, transport, store, rebootedJournal, selector, lowRamPool, prefs, nowMs = { nowSec * 1000L })

        val controller = CoreHostController(
            featureConfig = CoreHostFeatureConfig(remoteCoreUpdatesEnabled = true),
            store = store,
            slotPool = lowRamPool,
            preferences = prefs,
            journals = mapOf(CoreModuleId.TSUBASA to rebootedJournal),
            selectors = mapOf(CoreModuleId.TSUBASA to selector),
            updateEngines = mapOf(CoreModuleId.TSUBASA to engine),
            builtInNativeLibraryDir = nativeDir,
            apkVersionCode = 131,
            apiLevel = 34,
            abi = "arm64-v8a",
            scope = this,
        )

        val liveA = controller.startSession(
            CoreSessionRequest(
                attemptId = "lowram-1",
                configJson = validConfigJson("lr-1"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        publishSignedRelease(transport, releaseNumber = 5L, elfBytes = elfB, levikBuild = "314.72-B", nowSec = nowSec, apkMin = 120, apkMax = 150)
        val deferredOutcome = controller.syncEnabledModulesInBackground()[CoreModuleId.TSUBASA]
        assertTrue("Probe MUST defer on low-RAM device during active session", deferredOutcome is CoreSyncOutcome.StagedProbeDeferred)
        assertTrue("No :core_probe call allowed while primary is active on low-RAM", connector.probeCalls.isEmpty())

        // Stopping primary triggers deferred probe cleanly!
        liveA.stop(voluntary = true)
        advanceUntilIdle()
        assertTrue("Deferred probe should run once idle", connector.probeCalls.any { it == ":core_probe:$shaB" })
        assertTrue(controller.currentStatus(CoreModuleId.TSUBASA).readyForNextConnection)

        // 4. Denylist overrides EVERYTHING including built-in!
        publishSignedRelease(
            transport,
            releaseNumber = 6L,
            elfBytes = elfB,
            levikBuild = "314.72-B",
            nowSec = nowSec,
            deniedHashes = listOf(shaA, shaB),
            apkMin = 120,
            apkMax = 150,
        )
        val denyOutcome = controller.syncEnabledModulesInBackground()[CoreModuleId.TSUBASA]
        assertTrue(denyOutcome is CoreSyncOutcome.Failed)
        assertFalse("Denylist MUST disable even built-in module", controller.isModuleSupported(CoreModuleId.TSUBASA))
        assertEquals(CoreModuleLifecycleState.UNAVAILABLE_DENIED, controller.currentStatus(CoreModuleId.TSUBASA).state)
    }

    @Test
    fun `enforces physical-network unmetered policy, non-defect classification, and deterministic worker jitter`() {
        // VPN active + metered physical cellular -> blocked
        assertFalse(canDownloadCoreOnNetwork(activeUnmetered = true, physicalUnmetered = listOf(false), requireUnmetered = true))
        assertFalse(canDownloadCoreOnNetwork(activeUnmetered = true, physicalUnmetered = emptyList(), requireUnmetered = true))
        // VPN active + unmetered Wi-Fi -> allowed
        assertTrue(canDownloadCoreOnNetwork(activeUnmetered = true, physicalUnmetered = listOf(true), requireUnmetered = true))
        // User opted out of unmetered-only -> allowed
        assertTrue(canDownloadCoreOnNetwork(activeUnmetered = false, physicalUnmetered = listOf(false), requireUnmetered = false))

        // Environmental failures never quarantine a release
        assertEquals(
            SessionFailureCategory.EXTERNAL_NON_DEFECT,
            CoreVersionSelector.classifyErrorCode("handshake_failed").first,
        )
        assertEquals(
            SessionFailureCategory.EXTERNAL_NON_DEFECT,
            CoreVersionSelector.classifyErrorCode("timeout").first,
        )
        assertEquals(
            SessionFailureCategory.MODULE_DEFECT,
            CoreVersionSelector.classifyErrorCode("core_dlopen_failed").first,
        )

        // Worker jitter is deterministic and bounded [15..255] minutes
        val d0 = CoreUpdateWorker.initialDelayMinutesForBucket(0)
        val d99 = CoreUpdateWorker.initialDelayMinutesForBucket(99)
        assertEquals(15L, d0)
        assertTrue(d99 in 250L..255L)
    }

    @Test
    fun `cancel during startSession rethrows CancellationException without quarantining candidate`() = runTest {
        val nowSec = 1_800_000_000L
        val rootDir = tempFolder.newFolder("cancel-root")
        val elfB = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "cancel-B")
        val shaB = CoreManifestVerifier.sha256Hex(elfB)
        val store = CoreStore(rootDir, usableSpaceProvider = { 512L * 1024 * 1024 })
        store.storeVerifiedModule(
            CoreModuleId.TSUBASA,
            CoreAbiArtifact("arm64-v8a", 26, elfB.size.toLong(), shaB, "s/$shaB.so", "liblevik_core_tsubasa.so"),
            ByteArrayInputStream(elfB),
        )
        val journal = CoreLaunchJournal(File(rootDir, "journal/tsubasa.json"), CoreModuleId.TSUBASA)
        val entryB = StoredModuleEntry("tsubasa", "arm64-v8a", shaB, elfB.size.toLong(), "liblevik_core_tsubasa.so", "314.72-B", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 120, 150, 26, 2L)
        val selector = CoreVersionSelector(CoreModuleId.TSUBASA, journal, { null }, 130, 34, "arm64-v8a")
        selector.markCandidateDownloaded(entryB)
        selector.markCandidateProbed(shaB)

        val cancellingConnector = object : CoreHostSlotConnector {
            override suspend fun bindSlot(slotId: CoreProcessSlotId, timeoutMs: Long): CoreHostSlotConnection =
                object : CoreHostSlotConnection {
                    override val slotId = slotId
                    override val hostPid = 9999
                    override val loadedModuleSha256: String? = null
                    override val isAlive = true
                    override suspend fun describeAndSelfTest(moduleId: CoreModuleId, libraryPath: String, expectedSha256: String, hostApiVersion: Int): HostProbeOutcome = error("unused")
                    override suspend fun startSession(sessionId: String, moduleId: CoreModuleId, libraryPath: String, expectedSha256: String, hostApiVersion: Int, configSchema: Int, configJson: String, protectAndBind: (FileDescriptor) -> Boolean, primaryTransport: TsubasaTransport, alternatePath: TsubasaSecondaryPath?, onTerminalFailure: (String) -> Unit): HostStartOutcome {
                        throw kotlinx.coroutines.CancellationException("User cancelled prepare")
                    }
                    override suspend fun getStats(sessionId: String): NativeStatsOutput? = null
                    override suspend fun notifyNetworkChanged(sessionId: String) = false
                    override suspend fun notifyWake(sessionId: String) = false
                    override suspend fun stopSession(sessionId: String) = true
                    override suspend fun shutdownAndAwaitExit(timeoutMs: Long) = true
                    override fun unbind() = Unit
                }
        }
        val controller = CoreHostController(
            featureConfig = CoreHostFeatureConfig(),
            store = store,
            slotPool = CoreProcessSlotPool(cancellingConnector) { false },
            preferences = FakePreferences(),
            journals = mapOf(CoreModuleId.TSUBASA to journal),
            selectors = mapOf(CoreModuleId.TSUBASA to selector),
            apkVersionCode = 130,
            apiLevel = 34,
            abi = "arm64-v8a",
            scope = this,
            nowMs = { nowSec * 1000L },
        )

        val thrown = runCatching {
            controller.startSession(
                CoreSessionRequest(
                    attemptId = "cancel-1",
                    configJson = validConfigJson("s-cancel"),
                    serverGeneration = "gen2",
                    requiredCapabilities = setOf("streams", "datagrams"),
                    protectAndBind = { true },
                ),
            )
        }.exceptionOrNull()
        assertTrue("CancellationException must propagate", thrown is kotlinx.coroutines.CancellationException)
        assertTrue("Cancelled candidate must NOT be quarantined", journal.snapshot().quarantinedHashes.isEmpty())
        assertEquals(CandidateStage.PROBED, journal.snapshot().stagedCandidate?.stage)
        assertEquals(null, journal.snapshot().inFlightLaunch)
    }

    @Test
    fun `in-flight or cancelled probe never promotes DOWNLOADED candidate to TRIAL or makes it selectable`() = runTest {
        val nowSec = 1_800_000_000L
        val rootDir = tempFolder.newFolder("probe-race-root")
        val nativeDir = tempFolder.newFolder("probe-race-native")

        val elfA = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "probe-A")
        val shaA = CoreManifestVerifier.sha256Hex(elfA)
        File(nativeDir, "liblevik_core_tsubasa.so").writeBytes(elfA)

        val elfB = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "probe-B")
        val shaB = CoreManifestVerifier.sha256Hex(elfB)

        val store = CoreStore(rootDir, usableSpaceProvider = { 512L * 1024 * 1024 })
        store.storeVerifiedModule(
            CoreModuleId.TSUBASA,
            CoreAbiArtifact("arm64-v8a", 26, elfB.size.toLong(), shaB, "s/$shaB.so", "liblevik_core_tsubasa.so"),
            ByteArrayInputStream(elfB),
        )
        val journal = CoreLaunchJournal(File(rootDir, "journal/tsubasa.json"), CoreModuleId.TSUBASA)
        val builtInA = StoredModuleEntry("tsubasa", "arm64-v8a", shaA, elfA.size.toLong(), "liblevik_core_tsubasa.so", "314.72-A", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 130, 130, 26, 0L, isBuiltIn = true)
        val candB = StoredModuleEntry("tsubasa", "arm64-v8a", shaB, elfB.size.toLong(), "liblevik_core_tsubasa.so", "314.72-B", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 120, 150, 26, 2L)
        val selector = CoreVersionSelector(CoreModuleId.TSUBASA, journal, { builtInA }, 130, 34, "arm64-v8a")
        selector.markCandidateDownloaded(candB)

        val probeStarted = CompletableDeferred<Unit>()
        val probeRelease = CompletableDeferred<Unit>()
        val behaviors = mutableMapOf(shaA to ModuleBehavior("314.72-A", "A"))
        val baseConnector = FakeSlotConnector(behaviors)
        val racingConnector = object : CoreHostSlotConnector {
            override suspend fun bindSlot(slotId: CoreProcessSlotId, timeoutMs: Long): CoreHostSlotConnection {
                if (slotId != CoreProcessSlotId.PROBE) return baseConnector.bindSlot(slotId, timeoutMs)
                return object : CoreHostSlotConnection {
                    override val slotId = slotId
                    override val hostPid = 8888
                    override val loadedModuleSha256: String? = null
                    override val isAlive = true
                    override suspend fun describeAndSelfTest(moduleId: CoreModuleId, libraryPath: String, expectedSha256: String, hostApiVersion: Int): HostProbeOutcome {
                        probeStarted.complete(Unit)
                        probeRelease.await()
                        error("unreachable")
                    }
                    override suspend fun startSession(sessionId: String, moduleId: CoreModuleId, libraryPath: String, expectedSha256: String, hostApiVersion: Int, configSchema: Int, configJson: String, protectAndBind: (FileDescriptor) -> Boolean, primaryTransport: TsubasaTransport, alternatePath: TsubasaSecondaryPath?, onTerminalFailure: (String) -> Unit): HostStartOutcome = error("unused")
                    override suspend fun getStats(sessionId: String): NativeStatsOutput? = null
                    override suspend fun notifyNetworkChanged(sessionId: String) = false
                    override suspend fun notifyWake(sessionId: String) = false
                    override suspend fun stopSession(sessionId: String) = true
                    override suspend fun shutdownAndAwaitExit(timeoutMs: Long) = true
                    override fun unbind() = Unit
                }
            }
        }

        val keyRing = CoreTrustedKeyRing(primaryRoot = CoreRootKey("root-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(rootKp)))
        val verifier = CoreManifestVerifier(keyRing, CoreHostTestFixtures.TEST_PACKAGE, CoreModuleId.TSUBASA, "stable", 130, 34, "arm64-v8a", 10)
        val slotPool = CoreProcessSlotPool(racingConnector) { false }
        val prefs = FakePreferences()
        val engine = CoreUpdateEngine(CoreModuleId.TSUBASA, "stable", verifier, keyRing, InMemoryChannelTransport(), store, journal, selector, slotPool, prefs, nowMs = { nowSec * 1000L })
        val controller = CoreHostController(
            featureConfig = CoreHostFeatureConfig(),
            store = store,
            slotPool = slotPool,
            preferences = prefs,
            journals = mapOf(CoreModuleId.TSUBASA to journal),
            selectors = mapOf(CoreModuleId.TSUBASA to selector),
            updateEngines = mapOf(CoreModuleId.TSUBASA to engine),
            builtInNativeLibraryDir = nativeDir,
            apkVersionCode = 130,
            apiLevel = 34,
            abi = "arm64-v8a",
            scope = this,
            nowMs = { nowSec * 1000L },
        )

        // Start probe in background and wait until it is mid-selfTest
        val probeJob = launch { engine.probeCandidateNow(candB) }
        probeStarted.await()

        // A concurrent probe attempt MUST defer cleanly without quarantining candB!
        val concurrentProbe = engine.probeCandidateNow(candB)
        assertTrue(concurrentProbe is CoreSyncOutcome.StagedProbeDeferred)

        // While probe is in flight, stage MUST stay DOWNLOADED (never TRIAL!) and connect MUST pick built-in A!
        assertEquals(CandidateStage.DOWNLOADED, journal.snapshot().stagedCandidate?.stage)
        val sessionDuringProbe = controller.startSession(
            CoreSessionRequest(
                attemptId = "race-1",
                configJson = validConfigJson("race-s1"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        assertEquals(shaA, sessionDuringProbe.moduleSha256)
        assertFalse(sessionDuringProbe.isCandidateTrial)
        // Stop session while probe is still in flight; deferred probe check sees probeInFlight and skips cleanly.
        sessionDuringProbe.stop(voluntary = true)
        advanceUntilIdle()
        assertEquals(CandidateStage.DOWNLOADED, journal.snapshot().stagedCandidate?.stage)

        // Cancel in-flight probe (simulating WorkManager cancellation)
        probeJob.cancel()
        advanceUntilIdle()

        // Stage MUST still be DOWNLOADED (never TRIAL), inFlightLaunch cleared, not quarantined,
        // and next connect STILL picks A (never launches unprobed B)!
        assertEquals(CandidateStage.DOWNLOADED, journal.snapshot().stagedCandidate?.stage)
        assertEquals(null, journal.snapshot().inFlightLaunch)
        assertTrue(journal.snapshot().quarantinedHashes.isEmpty())
        val sessionAfterCancel = controller.startSession(
            CoreSessionRequest(
                attemptId = "race-2",
                configJson = validConfigJson("race-s2"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        assertEquals(shaA, sessionAfterCancel.moduleSha256)
        assertFalse(sessionAfterCancel.isCandidateTrial)
        // Unblock any deferred probe triggered on final session stop so runTest completes cleanly.
        probeRelease.complete(Unit)
        sessionAfterCancel.stop(voluntary = true)
        advanceUntilIdle()
    }

    @Test
    fun `rapid stop then start reconnect avoids busy race via standby slot, exposes isModuleHashDenied, and returns module_denied on first attempt`() = runTest {
        val nowSec = 1_800_000_000L
        val rootDir = tempFolder.newFolder("rapid-root")
        val nativeDir = tempFolder.newFolder("rapid-native")

        val elfA = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "rapid-A")
        val shaA = CoreManifestVerifier.sha256Hex(elfA)
        File(nativeDir, "liblevik_core_tsubasa.so").writeBytes(elfA)

        val oldDeniedSha = "de".repeat(32)
        val store = CoreStore(rootDir, usableSpaceProvider = { 512L * 1024 * 1024 })
        val journal = CoreLaunchJournal(File(rootDir, "journal/tsubasa.json"), CoreModuleId.TSUBASA)
        val builtInA = StoredModuleEntry("tsubasa", "arm64-v8a", shaA, elfA.size.toLong(), "liblevik_core_tsubasa.so", "314.72-A", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 130, 130, 26, 0L, isBuiltIn = true)
        journal.update { it.copy(deniedHashes = setOf(oldDeniedSha), lastFallbackReasonCode = CoreFallbackReason.NONE.code) }

        val allowFirstStopToFinish = CompletableDeferred<Unit>()
        val startedSlots = CopyOnWriteArrayList<CoreProcessSlotId>()
        val portSeq = AtomicInteger(42000)

        // Strict single-active-session slot: throws "busy" if startSession runs before stopSession finishes!
        val strictConnector = object : CoreHostSlotConnector {
            override suspend fun bindSlot(slotId: CoreProcessSlotId, timeoutMs: Long): CoreHostSlotConnection =
                object : CoreHostSlotConnection {
                    override val slotId = slotId
                    override val hostPid = 3000 + slotId.ordinal
                    override var loadedModuleSha256: String? = null
                    override val isAlive = true
                    private var activeSession: String? = null

                    override suspend fun describeAndSelfTest(moduleId: CoreModuleId, libraryPath: String, expectedSha256: String, hostApiVersion: Int): HostProbeOutcome = error("unused")

                    override suspend fun startSession(
                        sessionId: String,
                        moduleId: CoreModuleId,
                        libraryPath: String,
                        expectedSha256: String,
                        hostApiVersion: Int,
                        configSchema: Int,
                        configJson: String,
                        protectAndBind: (FileDescriptor) -> Boolean,
                        primaryTransport: TsubasaTransport,
                        alternatePath: TsubasaSecondaryPath?,
                        onTerminalFailure: (String) -> Unit,
                    ): HostStartOutcome {
                        if (activeSession != null) {
                            throw CoreHostException("busy", "Previous session not stopped yet on $slotId")
                        }
                        activeSession = sessionId
                        loadedModuleSha256 = expectedSha256
                        startedSlots += slotId
                        return HostStartOutcome(
                            proxyEndpoint = LocalProxyEndpoint("127.0.0.1", portSeq.incrementAndGet(), "user_rapid_1234567890", "pass_rapid_1234567890123456789012345678"),
                            moduleBuild = "314.72-A",
                            upstreamVersion = "314.72",
                        )
                    }

                    override suspend fun getStats(sessionId: String): NativeStatsOutput? = null
                    override suspend fun notifyNetworkChanged(sessionId: String) = true
                    override suspend fun notifyWake(sessionId: String) = true

                    override suspend fun stopSession(sessionId: String): Boolean {
                        if (slotId == CoreProcessSlotId.TSUBASA_PRIMARY) {
                            allowFirstStopToFinish.await()
                        }
                        if (activeSession == sessionId) activeSession = null
                        return true
                    }

                    override suspend fun shutdownAndAwaitExit(timeoutMs: Long): Boolean {
                        activeSession = null
                        return true
                    }

                    override fun unbind() = Unit
                }
        }

        val selector = CoreVersionSelector(CoreModuleId.TSUBASA, journal, { builtInA }, 130, 34, "arm64-v8a")
        val controller = CoreHostController(
            featureConfig = CoreHostFeatureConfig(),
            store = store,
            slotPool = CoreProcessSlotPool(strictConnector) { false },
            preferences = FakePreferences(),
            journals = mapOf(CoreModuleId.TSUBASA to journal),
            selectors = mapOf(CoreModuleId.TSUBASA to selector),
            builtInNativeLibraryDir = nativeDir,
            apkVersionCode = 130,
            apiLevel = 34,
            abi = "arm64-v8a",
            scope = this,
            nowMs = { nowSec * 1000L },
        )

        // isModuleHashDenied reflects real denylist even when active module is healthy with lastFallbackReason == NONE
        assertTrue(controller.isModuleHashDenied(CoreModuleId.TSUBASA, oldDeniedSha))
        assertTrue(controller.isModuleHashDenied(CoreModuleId.TSUBASA, oldDeniedSha.uppercase()))
        assertFalse(controller.isModuleHashDenied(CoreModuleId.TSUBASA, shaA))
        assertFalse(controller.isModuleHashDenied(CoreModuleId.TSUBASA, "not-a-sha"))

        // Rapid stop -> immediate start reconnect while :core_tsubasa stopSession() is still in flight
        val s1 = controller.startSession(
            CoreSessionRequest(
                attemptId = "rapid-1",
                configJson = validConfigJson("rapid-s1"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        assertEquals(listOf(CoreProcessSlotId.TSUBASA_PRIMARY), startedSlots)

        // Initiate stop (does NOT complete until allowFirstStopToFinish is completed!)
        s1.stop(voluntary = true)

        // Immediate reconnect MUST cleanly acquire :core_tsubasa_standby instead of colliding with "busy"!
        val s2 = controller.startSession(
            CoreSessionRequest(
                attemptId = "rapid-2",
                configJson = validConfigJson("rapid-s2"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        assertEquals(listOf(CoreProcessSlotId.TSUBASA_PRIMARY, CoreProcessSlotId.TSUBASA_STANDBY), startedSlots)

        // Unblock s1's teardown and stop s2 cleanly
        allowFirstStopToFinish.complete(Unit)
        s2.stop(voluntary = true)
        advanceUntilIdle()

        // First connect attempt when all local compatible modules (including built-in) are denied -> "module_denied"
        journal.update { it.copy(deniedHashes = it.deniedHashes + shaA) }
        val deniedErr = runCatching {
            controller.startSession(
                CoreSessionRequest(
                    attemptId = "denied-first",
                    configJson = validConfigJson("denied-s1"),
                    serverGeneration = "gen2",
                    requiredCapabilities = setOf("streams", "datagrams"),
                    protectAndBind = { true },
                ),
            )
        }.exceptionOrNull() as CoreHostException
        assertEquals("module_denied", deniedErr.code)
    }

    @Test
    fun `idle warm slots retire after timeout and immediately on retireIdleSlots while deduplicating standby`() = runTest {
        val nowSec = 1_800_000_000L
        val rootDir = tempFolder.newFolder("idle-reap-root")
        val nativeDir = tempFolder.newFolder("idle-reap-native")
        val elfA = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "idle-A")
        val shaA = CoreManifestVerifier.sha256Hex(elfA)
        File(nativeDir, "liblevik_core_tsubasa.so").writeBytes(elfA)

        val behaviors = mutableMapOf(shaA to ModuleBehavior("314.72-A", "A"))
        val connector = FakeSlotConnector(behaviors)
        val store = CoreStore(rootDir, usableSpaceProvider = { 512L * 1024 * 1024 })
        val journal = CoreLaunchJournal(File(rootDir, "journal/tsubasa.json"), CoreModuleId.TSUBASA)
        val builtInA = StoredModuleEntry("tsubasa", "arm64-v8a", shaA, elfA.size.toLong(), "liblevik_core_tsubasa.so", "314.72-A", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 130, 130, 26, 0L, isBuiltIn = true)
        val selector = CoreVersionSelector(CoreModuleId.TSUBASA, journal, { builtInA }, 130, 34, "arm64-v8a")
        val controller = CoreHostController(
            featureConfig = CoreHostFeatureConfig(idleSlotTimeoutMs = 45_000L),
            store = store,
            slotPool = CoreProcessSlotPool(connector) { false },
            preferences = FakePreferences(),
            journals = mapOf(CoreModuleId.TSUBASA to journal),
            selectors = mapOf(CoreModuleId.TSUBASA to selector),
            builtInNativeLibraryDir = nativeDir,
            apkVersionCode = 130,
            apiLevel = 34,
            abi = "arm64-v8a",
            scope = this,
            nowMs = { nowSec * 1000L },
        )

        // 1. Voluntary stop keeps slot warm briefly, then reaps it after idleSlotTimeoutMs.
        val s1 = controller.startSession(
            CoreSessionRequest(
                attemptId = "idle-1",
                configJson = validConfigJson("idle-s1"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        val pid1 = connector.bindHistory.last().second
        s1.stop(voluntary = true)
        advanceTimeBy(10_000L)
        assertTrue("Slot should stay warm briefly for rapid reconnect", connector.shutdownHistory.none { it.second == pid1 })
        advanceTimeBy(36_000L)
        assertTrue("Idle slot must shut down after idleSlotTimeoutMs", connector.shutdownHistory.any { it.second == pid1 })

        // 2. Explicit retireIdleSlots() shuts down immediately on disconnect/engine switch.
        val s2 = controller.startSession(
            CoreSessionRequest(
                attemptId = "idle-2",
                configJson = validConfigJson("idle-s2"),
                serverGeneration = "gen2",
                requiredCapabilities = setOf("streams", "datagrams"),
                protectAndBind = { true },
            ),
        )
        val pid2 = connector.bindHistory.last().second
        s2.stop(voluntary = true)
        controller.retireIdleSlots()
        advanceTimeBy(1L)
        assertTrue("Explicit retireIdleSlots must retire immediately without 45s wait", connector.shutdownHistory.any { it.second == pid2 })
    }

    @Test
    fun `unchanged pointer skips manifest fetch and journal fsync and retryable rules avoid retry storms`() = runTest {
        val nowSec = 1_800_000_000L
        val nowMs = AtomicLong(nowSec * 1000L)
        val rootDir = tempFolder.newFolder("manifest-skip-root")
        val nativeDir = tempFolder.newFolder("manifest-skip-native")
        val elfA = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "skip-A")
        val shaA = CoreManifestVerifier.sha256Hex(elfA)
        File(nativeDir, "liblevik_core_tsubasa.so").writeBytes(elfA)
        val elfB = CoreHostTestFixtures.buildSyntheticElf(abi = "arm64-v8a", payloadMarker = "skip-B")
        val shaB = CoreManifestVerifier.sha256Hex(elfB)

        val keyRing = CoreTrustedKeyRing(
            primaryRoot = CoreRootKey("root-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(rootKp)),
            initialReleaseKeys = listOf(
                CorePublicKeyEntry("ptr-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(ptrKp), roles = setOf(CoreKeyRole.CHANNEL_POINTER), notBeforeEpochSeconds = nowSec - 3600, notAfterEpochSeconds = nowSec + 86_400),
                CorePublicKeyEntry("rel-1", publicKeyBase64 = CoreHostTestFixtures.publicKeyBase64(relKp), roles = setOf(CoreKeyRole.MANIFEST_RELEASE), notBeforeEpochSeconds = nowSec - 3600, notAfterEpochSeconds = nowSec + 86_400),
            ),
        )
        val journalFile = File(rootDir, "journal/tsubasa.json")
        val journal = CoreLaunchJournal(journalFile, CoreModuleId.TSUBASA)
        val store = CoreStore(rootDir, usableSpaceProvider = { 512L * 1024 * 1024 })
        val builtInA = StoredModuleEntry("tsubasa", "arm64-v8a", shaA, elfA.size.toLong(), "liblevik_core_tsubasa.so", "314.72-A", "314.72", 1, listOf(1), listOf("gen2"), listOf("streams", "datagrams"), 130, 130, 26, 0L, isBuiltIn = true)
        val selector = CoreVersionSelector(CoreModuleId.TSUBASA, journal, { builtInA }, 130, 34, "arm64-v8a", nowMs = nowMs::get)
        val connector = FakeSlotConnector(mutableMapOf(shaA to ModuleBehavior("314.72-A", "A"), shaB to ModuleBehavior("314.72-B", "B")))
        val slotPool = CoreProcessSlotPool(connector) { false }
        val prefs = FakePreferences()
        val transport = InMemoryChannelTransport()
        val verifier = CoreManifestVerifier(keyRing, CoreHostTestFixtures.TEST_PACKAGE, CoreModuleId.TSUBASA, "stable", 130, 34, "arm64-v8a", 10)
        val updateEngine = CoreUpdateEngine(CoreModuleId.TSUBASA, "stable", verifier, keyRing, transport, store, journal, selector, slotPool, prefs, nowMs = nowMs::get)

        val updates = mutableListOf<String>()
        val controller = CoreHostController(
            featureConfig = CoreHostFeatureConfig(remoteCoreUpdatesEnabled = true),
            store = store,
            slotPool = slotPool,
            preferences = prefs,
            journals = mapOf(CoreModuleId.TSUBASA to journal),
            selectors = mapOf(CoreModuleId.TSUBASA to selector),
            updateEngines = mapOf(CoreModuleId.TSUBASA to updateEngine),
            builtInNativeLibraryDir = nativeDir,
            apkVersionCode = 130,
            apiLevel = 34,
            abi = "arm64-v8a",
            scope = this,
            nowMs = nowMs::get,
            onUpdate = { updates += "${it.status}:${it.reason}" },
        )

        // Metered network skip must NOT emit "checking" before network policy check.
        prefs.networkAllowed = false
        val meteredOutcome = controller.syncEnabledModulesInBackground()[CoreModuleId.TSUBASA]
        assertEquals(CoreSyncOutcome.SkippedNetworkPolicy, meteredOutcome)
        assertFalse("Metered skip must not report checking", updates.any { it.startsWith("checking:") })
        // Periodic SkippedNetworkPolicy and StagedProbeDeferred must not trigger retry storms.
        assertFalse(CoreSyncOutcome.SkippedNetworkPolicy.retryable(fromHint = false))
        assertTrue(CoreSyncOutcome.SkippedNetworkPolicy.retryable(fromHint = true))
        assertFalse(CoreSyncOutcome.StagedProbeDeferred(builtInA).retryable(fromHint = true))
        assertFalse(CoreSyncOutcome.StagedProbeDeferred(builtInA).retryable(fromHint = false))

        // Sync release 2, promote to active, then remove manifest from transport and re-sync same pointer.
        prefs.networkAllowed = true
        publishSignedRelease(transport, releaseNumber = 2L, elfBytes = elfB, levikBuild = "314.72-B", nowSec = nowSec)
        assertTrue(controller.syncEnabledModulesInBackground()[CoreModuleId.TSUBASA] is CoreSyncOutcome.StagedAndProbed)
        assertTrue(selector.promoteCandidate(shaB))
        assertNotEquals(null, journal.snapshot().activeEntry?.manifestSha256)

        // Remove manifest & sig so any manifest download would fail; re-checking same pointer must succeed via pointer match!
        transport.files.remove("stable/tsubasa/manifests/rel-2.json")
        transport.files.remove("stable/tsubasa/manifests/rel-2.json.sig")
        val beforeMtime = journalFile.lastModified()
        assertTrue(journalFile.setLastModified(beforeMtime - 10_000L))
        val pinnedMtime = journalFile.lastModified()
        nowMs.addAndGet(60_000L)

        val recheck = controller.syncEnabledModulesInBackground()[CoreModuleId.TSUBASA]
        assertEquals(CoreSyncOutcome.UpToDate(2L), recheck)
        assertEquals("Unchanged pointer check must not rewrite/fsync journal", pinnedMtime, journalFile.lastModified())
        assertEquals(nowMs.get(), journal.snapshot().lastCheckedAtEpochMs)
    }
}
