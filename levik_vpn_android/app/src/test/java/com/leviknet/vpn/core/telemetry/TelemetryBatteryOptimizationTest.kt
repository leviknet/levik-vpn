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
