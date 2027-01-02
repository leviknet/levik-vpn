package com.leviknet.vpn.core.telemetry

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TelemetryBatteryOptimizationTest {
    private lateinit var directory: File
    private var now = 1_760_000_000_000L
    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("telemetry-battery").toFile()
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun `noop probeSucceeded does not mutate recorder or write telemetry queue to disk`() = scope.runTest {
        val client = TelemetryClientInfo("2.8.39", "15", "google")
        val settings = TelemetrySessionSettings(false, true, false, false)
        val recorder = SessionRecorder(client, SessionTrigger.USER, settings, { now })
        val v0 = recorder.mutationVersion
        recorder.probeSucceeded()
        assertEquals(v0, recorder.mutationVersion)
        recorder.probeFailed(listOf("timeout"))
        assertTrue(recorder.mutationVersion > v0)
        val v1 = recorder.mutationVersion
        recorder.probeSucceeded()
        assertTrue(recorder.mutationVersion > v1)
        val v2 = recorder.mutationVersion
        recorder.probeSucceeded()
        assertEquals(v2, recorder.mutationVersion)

        val transport = object : TelemetryTransport {
            override suspend fun send(body: String) = SendOutcome.SENT
        }
        val telemetry = ConnectionTelemetry(directory, client, transport, scope) { now }
        telemetry.setEnabled(true)
        telemetry.begin(SessionTrigger.USER, settings)
        runCurrent()
        // Repeated healthy probes with zero prior failures must not trigger disk persistence.
        repeat(5) {
            telemetry.record { it.probeSucceeded() }
            advanceTimeBy(35_000L)
            runCurrent()
        }
        assertFalse(File(directory, "queue.json").exists())

        // A real mutation persists after PERSIST_DELAY_MS.
        telemetry.record { it.pause() }
        advanceTimeBy(31_000L)
        runCurrent()
        assertTrue(File(directory, "queue.json").exists())
        telemetry.setEnabled(false)
    }

    @Test
    fun `idle Tsubasa keepalive samples update in memory without triggering 30s disk writes`() = scope.runTest {
        val client = TelemetryClientInfo("2.8.50", "15", "google")
        val settings = TelemetrySessionSettings(false, true, false, false)
        val sentBodies = mutableListOf<String>()
        val transport = object : TelemetryTransport {
            override suspend fun send(body: String): SendOutcome {
                sentBodies += body
                return SendOutcome.SENT
            }
        }
        val telemetry = ConnectionTelemetry(directory, client, transport, scope) { now }
        telemetry.setEnabled(true)
        telemetry.begin(SessionTrigger.USER, settings)
        val marker = Any()
        val module = TsubasaModule("direct-314.72-4", "builtin", 0L, false)
        val baseMetrics = TurboMetrics(
            directUp = 100, directDown = 200, transitUp = 0, transitDown = 0,
            wifiUp = 100, wifiDown = 200, mobileUp = 0, mobileDown = 0, otherUp = 0, otherDown = 0,
            mobileTransitUp = 0, mobileTransitDown = 0, comparisons = 0, pathFailures = 0,
        )
        val started = TsubasaTelemetry(
            moduleVer = "314.72", abi = "arm64-v8a", hostApi = 1, generation = "gen2",
            stage = TsubasaTelemetryStage.STARTED, module = module, runMarker = marker,
            rttMs = 30, lossPct = 0, fecOverheadPct = 10,
            turbo = TurboDiagnostics("waiting", "low_demand", 0, 0, 0, metrics = baseMetrics),
        )
        telemetry.recordTsubasa(started)
        advanceTimeBy(2_000L)
        runCurrent()
        val queueFile = File(directory, "queue.json")
        assertTrue(queueFile.exists())
        assertTrue(queueFile.delete())

        // Feed 10 idle keepalive samples with changing directUp/Down, wifiUp/Down, rttMs, and benign
        // Turbo state flaps -> MUST NOT rewrite queue.json every 30s or fire extra uploads.
        val beforeSent = sentBodies.size
        repeat(10) { idx ->
            val bumped = baseMetrics.copy(
                directUp = 100L + (idx + 1) * 64L,
                directDown = 200L + (idx + 1) * 64L,
                wifiUp = 100L + (idx + 1) * 64L,
                wifiDown = 200L + (idx + 1) * 64L,
            )
            val state = if (idx % 2 == 0) "waiting" else "cooldown"
            val reason = if (idx % 2 == 0) "low_demand" else "no_gain"
            telemetry.recordTsubasa(
                started.copy(
                    rttMs = 30 + idx,
                    turbo = TurboDiagnostics(state, reason, 0, 0, idx.toLong(), metrics = bumped),
                ),
                sampleOnly = true,
            )
            advanceTimeBy(35_000L)
            runCurrent()
        }
        assertFalse("Idle Tsubasa keepalive ticks must not rewrite queue.json", queueFile.exists())
        assertEquals(beforeSent, sentBodies.size)

        // Finalizing the session still captures the latest in-memory directUp/Down and rttMs.
        telemetry.finish(EndBy.USER, "user")
        runCurrent()
        val finalTsubasa = Json.parseToJsonElement(sentBodies.last())
            .jsonObject.getValue("sessions").jsonArray.single()
            .jsonObject.getValue("tsubasa").jsonObject
        assertEquals("39", finalTsubasa.getValue("rttMs").jsonPrimitive.content)
        assertEquals(
            "740",
            finalTsubasa.getValue("turboMetrics").jsonObject.getValue("directUp").jsonPrimitive.content,
        )
        telemetry.setEnabled(false)
    }

    @Test
    fun `concurrent flush during in-flight upload does not strand final session report`() = scope.runTest {
        val client = TelemetryClientInfo("2.8.39", "15", "google")
        val settings = TelemetrySessionSettings(false, true, false, false)
        val firstSendStarted = CompletableDeferred<Unit>()
        val releaseFirstSend = CompletableDeferred<Unit>()
        val sentBodies = mutableListOf<String>()
        val transport = object : TelemetryTransport {
            override suspend fun send(body: String): SendOutcome {
                sentBodies += body
                if (sentBodies.size == 1) {
                    firstSendStarted.complete(Unit)
                    releaseFirstSend.await()
                }
                return SendOutcome.SENT
            }
        }
        val telemetry = ConnectionTelemetry(directory, client, transport, scope) { now }
        telemetry.setEnabled(true)
        telemetry.begin(SessionTrigger.USER, settings)
        telemetry.record { it.connected() }
        telemetry.persist()
        val firstFlush = launch { telemetry.flush() }
        runCurrent()
        assertTrue(firstSendStarted.isCompleted)

        // While first checkpoint flush is in flight, session finishes and requests another flush.
        telemetry.finish(EndBy.USER, "user")
        runCurrent()
        releaseFirstSend.complete(Unit)
        firstFlush.join()
        runCurrent()

        assertEquals(2, sentBodies.size)
        val lastSession = Json.parseToJsonElement(sentBodies.last())
            .jsonObject["sessions"]!!.jsonArray.single().jsonObject
        assertTrue(lastSession["final"]!!.jsonPrimitive.boolean)
        assertTrue(TelemetryQueue(directory) { now }.pending().isEmpty())
        telemetry.setEnabled(false)
    }
}
