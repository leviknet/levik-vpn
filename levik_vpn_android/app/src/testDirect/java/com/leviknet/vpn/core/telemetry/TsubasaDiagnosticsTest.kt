package com.leviknet.vpn.core.telemetry

import com.leviknet.vpn.corehost.CoreNativeBridge
import com.leviknet.vpn.corehost.CoreUpdateWorker
import com.leviknet.vpn.corehost.NativeStatsOutput
import com.leviknet.vpn.corehost.turboDiagnostics
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class TsubasaDiagnosticsTest {
    @get:Rule val folder = TemporaryFolder()

    private val module = TsubasaModule("direct-314.72-3", "downloaded", 2L, true)
    private val update = CoreUpdateObservation("trial", "awaiting_verification", 2L)
    private val turbo = TurboDiagnostics("active", "contributing", 123, 456, 1, true)
    private val report = TsubasaTelemetry(
        moduleVer = "314.72", abi = "arm64-v8a", hostApi = 1, generation = "gen2",
        stage = TsubasaTelemetryStage.STARTED, module = module, update = update, turbo = turbo,
    )

    private val metrics = TurboMetrics(
        directUp = 100, directDown = 200, transitUp = 71, transitDown = 82,
        wifiUp = 100, wifiDown = 200, mobileUp = 70, mobileDown = 80, otherUp = 1, otherDown = 2,
        mobileTransitUp = 70, mobileTransitDown = 80, comparisons = 1, pathFailures = 0,
        beforeBps = 1_000_000, afterBps = 1_700_000,
    )

    @Test
    fun nativeMetricsRoundTripWithoutUnknownFieldsOrInventedRuntime() {
        val raw = """{"turboState":"active","turboReason":"contributing","turboBytesUp":71,
            "turboBytesDown":82,"turboAttempts":1,"turboMetrics":{
            "directUp":100,"directDown":200,"transitUp":71,"transitDown":82,
            "wifiUp":100,"wifiDown":200,"mobileUp":70,"mobileDown":80,"otherUp":1,"otherDown":2,
            "mobileTransitUp":70,"mobileTransitDown":80,"comparisons":1,"pathFailures":0,
            "beforeBps":1000000,"afterBps":1700000,"private":"not-forwarded"}}"""
        val wire = CoreNativeBridge.WIRE_JSON
        val parsed = wire.decodeFromString(NativeStatsOutput.serializer(), raw).turboDiagnostics()!!
        assertEquals(metrics, parsed.metrics)
        val snapshot = report.copy(turbo = parsed)
        val fields = tsubasaTelemetryObject(snapshot)!!
        assertEquals(Json.encodeToJsonElement(TurboMetrics.serializer(), metrics), fields["turboMetrics"])
        assertFalse("not-forwarded" in fields.toString())
        assertFalse("turboMetrics" in tsubasaTelemetryObject(snapshot.copy(module = null))!!)
        assertFalse("turboMetrics" in tsubasaTelemetryObject(snapshot.copy(module = module.copy(build = "bad/url")))!!)
        val incomplete = wire.decodeFromString(NativeStatsOutput.serializer(), raw.replace("wifiUp", "missing"))
        assertNull(incomplete.turboDiagnostics()!!.metrics)
        assertEquals(71L, incomplete.turboDiagnostics()!!.bytesUp)
    }

    @Test
    fun rejectUnbalancedCountersInvalidComparisonsUnsafeFieldsAndOutOfOrderSnapshots() {
        val zero = metrics.copy(comparisons = 0, beforeBps = null, afterBps = null)
        assertTrue(zero.validAfter())
        assertTrue(metrics.copy(afterBps = 0, pathFailures = 1, pathError = "timeout").validAfter(zero))
        for (invalid in listOf(
            metrics.copy(wifiUp = 99), metrics.copy(otherDown = -1),
            metrics.copy(mobileTransitUp = 71), metrics.copy(mobileTransitDown = 81),
            metrics.copy(comparisons = 0), metrics.copy(beforeBps = 0), metrics.copy(afterBps = null),
            metrics.copy(beforeBps = 9_007_199_254_740_992),
            metrics.copy(pathError = "network"), metrics.copy(pathFailures = 1, pathError = "raw/address"),
            metrics.copy(wifiUp = 0, mobileUp = 170, mobileTransitUp = 60),
        )) {
            assertFalse(invalid.validAfter())
            assertFalse("turboMetrics" in tsubasaTelemetryObject(report.copy(turbo = turbo.copy(metrics = invalid)))!!)
        }
        val prev = turbo.copy(metrics = metrics)
        val delayed = turbo.copy(metrics = zero, bytesUp = 5, attempts = 0)
        assertEquals(prev, delayed.mergedWith(prev))
        assertEquals(prev, turbo.mergedWith(prev))
        assertEquals(prev, turbo.copy(state = "invalid").mergedWith(prev))
    }

    @Test
    fun transientStatsLossPreservesCountersOnlyForTheCurrentRun() {
        val recorder = SessionRecorder(
            TelemetryClientInfo("2.8.50", "15", "test"), SessionTrigger.USER,
            TelemetrySessionSettings(false, true, false, false), { 120_000L },
        )
        val run = report.copy(runMarker = Any(), turbo = turbo.copy(metrics = metrics))
        recorder.setTsubasa(run)
        recorder.setTsubasa(run.copy(turbo = null), sampleOnly = true)
        val first = recorder.snapshot().getValue("tsubasa").jsonObject
        assertTrue("turboMetrics" in first)
        assertFalse("runMarker" in first)
        recorder.setTsubasa(run.copy(turbo = null, runMarker = Any()))
        recorder.setTsubasa(run, sampleOnly = true)
        assertFalse("turboMetrics" in recorder.snapshot().getValue("tsubasa").jsonObject)
    }

    @Test
    fun comparisonsCoalesceButPathFailuresAndActivationPreemptTheWait() = runTest {
        val batches = mutableListOf<String>()
        val telemetry = ConnectionTelemetry(
            folder.newFolder(), TelemetryClientInfo("2.8.50", "15", "test"),
            object : TelemetryTransport {
                override suspend fun send(body: String): SendOutcome {
                    batches += body
                    return SendOutcome.SENT
                }
            },
            backgroundScope, now = { 1_800_000_000_000L + testScheduler.currentTime },
        )
        fun send(sample: TurboMetrics, state: String = "probing") {
            telemetry.recordTsubasa(report.copy(turbo = turbo.copy(state = state, metrics = sample)))
        }
        fun last() = Json.parseToJsonElement(batches.last()).jsonObject.getValue("sessions")
            .jsonArray.single().jsonObject.getValue("tsubasa").jsonObject
        telemetry.setEnabled(true)
        runCurrent()
        telemetry.begin(SessionTrigger.USER, TelemetrySessionSettings(false, true, false, false))
        send(metrics.copy(comparisons = 0, beforeBps = null, afterBps = null))
        advanceTimeBy(1_001)
        send(metrics)
        advanceTimeBy(1_001)
        assertEquals(2, batches.size)
        send(metrics.copy(comparisons = 2))
        advanceTimeBy(12_000)
        send(metrics.copy(comparisons = 3))
        advanceTimeBy(17_000)
        assertEquals(2, batches.size)
        advanceTimeBy(1_001)
        assertEquals(3, batches.size)
        assertEquals("3", last().getValue("turboMetrics").jsonObject["comparisons"].toString())
        val next = metrics.copy(comparisons = 4)
        send(next)
        advanceTimeBy(1_001)
        val failure = next.copy(pathFailures = 1, pathError = "protect")
        send(failure)
        advanceTimeBy(1_001)
        assertEquals(4, batches.size)
        assertEquals("protect", last().getValue("turboMetrics").jsonObject.getValue("pathError").jsonPrimitive.content)
        send(failure.copy(comparisons = 5))
        send(failure.copy(comparisons = 5), state = "active")
        advanceTimeBy(1_001)
        assertEquals(5, batches.size)
        assertEquals("true", last()["turboContributed"].toString())
        val flowing = failure.copy(comparisons = 5, transitDown = 300_082, mobileDown = 300_080, mobileTransitDown = 300_080)
        send(flowing, state = "active")
        advanceTimeBy(30_000)
        assertEquals(5, batches.size)
        send(flowing, state = "active")
        advanceTimeBy(1_001)
        assertEquals(6, batches.size)
        assertEquals("300080", last().getValue("turboMetrics").jsonObject["mobileTransitDown"].toString())
        send(flowing.copy(comparisons = 6), state = "active")
        telemetry.setEnabled(false)
        advanceTimeBy(40_000)
        assertEquals(6, batches.size)
    }

    @Test
    fun onlyObservedBuildAndContributingPathGetEvidence() {
        val fields = tsubasaTelemetryObject(report)!!
        assertEquals("314.72", fields["moduleVer"]?.jsonPrimitive?.content)
        assertEquals(module.build, fields["levikBuild"]?.jsonPrimitive?.content)
        assertEquals("downloaded", fields["moduleSource"]?.jsonPrimitive?.content)
        assertEquals("2", fields["moduleRevision"].toString())
        assertEquals("true", fields["candidateTrial"].toString())
        assertEquals("true", fields["turboContributed"].toString())
        assertEquals("true", fields["secondaryInterface"].toString())
        val preRun = tsubasaTelemetryObject(report.copy(stage = TsubasaTelemetryStage.FAILED))!!
        assertFalse("moduleSource" in preRun || "candidateTrial" in preRun || "turboState" in preRun)
        val empty = tsubasaTelemetryObject(report.copy(turbo = turbo.copy(bytesUp = 0, bytesDown = 0)))!!
        assertFalse("turboContributed" in empty || "secondaryInterface" in empty)
        val probing = tsubasaTelemetryObject(report.copy(turbo = turbo.copy(state = "probing", reason = "measuring")))!!
        assertFalse("turboContributed" in probing || "secondaryInterface" in probing)
        val unsafe = report.copy(
            module = module.copy(build = "secret/address"), turbo = turbo.copy(reason = "secret"),
            update = update.copy(reason = "secret"),
        )
        assertFalse(tsubasaTelemetryObject(unsafe).toString().contains("secret"))
        assertNull(update.anonymousBody("2.8.50", "unknown"))
    }

    @Test
    fun consentGuardsStandaloneUpdatesAndLiveCheckpoints() = runTest {
        val checks = mutableListOf<String>()
        val batches = mutableListOf<String>()
        val telemetry = ConnectionTelemetry(
            folder.newFolder(), TelemetryClientInfo("2.8.50", "15", "test"),
            object : TelemetryTransport {
                override suspend fun send(body: String): SendOutcome {
                    batches += body
                    return SendOutcome.SENT
                }
                override suspend fun sendCoreUpdate(body: String): SendOutcome {
                    checks += body
                    return SendOutcome.SENT
                }
            },
            backgroundScope,
        )
        telemetry.reportCoreUpdate("arm64-v8a", update)
        telemetry.recordTsubasa(report)
        runCurrent()
        assertTrue(checks.isEmpty() && batches.isEmpty())
        telemetry.setEnabled(true)
        telemetry.reportCoreUpdate("arm64-v8a", update)
        runCurrent()
        assertEquals(
            setOf("v", "app", "abi", "updateStatus", "updateReason", "catalogRevision"),
            Json.parseToJsonElement(checks.single()).jsonObject.keys,
        )
        telemetry.begin(SessionTrigger.USER, TelemetrySessionSettings(false, true, false, false))
        telemetry.recordTsubasa(report.copy(turbo = null))
        telemetry.recordTsubasa(report.copy(stage = TsubasaTelemetryStage.VERIFIED, turbo = null))
        advanceTimeBy(1_001)
        fun session(body: String) = Json.parseToJsonElement(body).jsonObject.getValue("sessions").jsonArray.single().jsonObject
        val live = session(batches.single())
        assertEquals("false", live["final"].toString())
        telemetry.recordTsubasa(report, sampleOnly = true)
        advanceTimeBy(1_001)
        val active = session(batches.last())
        assertEquals("verified", active.getValue("tsubasa").jsonObject.getValue("stage").jsonPrimitive.content)
        assertEquals("true", active.getValue("tsubasa").jsonObject["turboContributed"].toString())
        telemetry.finish(EndBy.USER, null)
        runCurrent()
        val end = session(batches.last())
        assertEquals("true", end["final"].toString())
        assertEquals(live["sid"], end["sid"])
        assertEquals(active["tsubasa"], end["tsubasa"])
        telemetry.reportCoreUpdate("arm64-v8a", update)
        telemetry.setEnabled(false)
        runCurrent()
        assertEquals(1, checks.size)
    }

    @Test
    fun oldAndExtendedNativeStatsDecodeWithTheSameBridge() {
        val wire = CoreNativeBridge.WIRE_JSON
        val old = wire.decodeFromString(NativeStatsOutput.serializer(), """{"connected":true,"rxBytes":20}""")
        assertNull(old.turboState)
        val extended = wire.decodeFromString(
            NativeStatsOutput.serializer(),
            """{"connected":true,"turboState":"active","turboReason":"contributing","turboBytesUp":123,"turboBytesDown":456,"turboAttempts":1}""",
        )
        assertEquals(123L, extended.turboBytesUp)
        assertEquals(456L, extended.turboBytesDown)
        assertEquals("active", extended.turboState)
        assertEquals("contributing", extended.turboReason)
        assertEquals(1L, extended.turboAttempts)
    }

    @Test
    fun hintsInsideThrottleWindowAreDelayedInsteadOfLost() {
        assertEquals(0L, CoreUpdateWorker.hintDelayMs(0, 100))
        assertEquals(899_999L, CoreUpdateWorker.hintDelayMs(100, 101))
        assertEquals(0L, CoreUpdateWorker.hintDelayMs(200, 101))
        assertEquals(0L, CoreUpdateWorker.hintDelayMs(100, 900_100))
    }

    @Test
    fun benignTurboFlapsTransientCoreChecksAndRetryBackoffAvoidUploadStorms() = runTest {
        val coreChecks = mutableListOf<String>()
        val batches = mutableListOf<String>()
        var outcome = SendOutcome.SENT
        val telemetry = ConnectionTelemetry(
            folder.newFolder(), TelemetryClientInfo("2.8.50", "15", "test"),
            object : TelemetryTransport {
                override suspend fun send(body: String): SendOutcome {
                    batches += body
                    return outcome
                }
                override suspend fun sendCoreUpdate(body: String): SendOutcome {
                    coreChecks += body
                    return SendOutcome.SENT
                }
            },
            backgroundScope, now = { 1_800_000_000_000L + testScheduler.currentTime },
        )
        telemetry.setEnabled(true)
        runCurrent()

        // Transient "checking" and "queued" observations must not send standalone HTTPS POSTs.
        telemetry.reportCoreUpdate("arm64-v8a", CoreUpdateObservation("checking", "periodic", 2L))
        telemetry.reportCoreUpdate("arm64-v8a", CoreUpdateObservation("queued", "pending_check", 2L))
        telemetry.reportCoreUpdate("arm64-v8a", CoreUpdateObservation("activated", null, 2L))
        runCurrent()
        assertEquals(1, coreChecks.size)

        // Initial session report fires once; benign Turbo state flaps must NOT trigger 1s uploads.
        telemetry.begin(SessionTrigger.USER, TelemetrySessionSettings(false, true, false, false))
        val marker = Any()
        val zeroMetrics = metrics.copy(
            comparisons = 0, beforeBps = null, afterBps = null,
            transitUp = 0, transitDown = 0, mobileUp = 0, mobileDown = 0,
            otherUp = 0, otherDown = 0, mobileTransitUp = 0, mobileTransitDown = 0,
        )
        telemetry.recordTsubasa(report.copy(runMarker = marker, turbo = turbo.copy(state = "waiting", reason = "low_demand", bytesUp = 0, bytesDown = 0, metrics = zeroMetrics)))
        advanceTimeBy(1_001)
        assertEquals(1, batches.size)
        for ((state, reason) in listOf("requesting" to "demand", "connecting" to "starting", "probing" to "measuring", "cooldown" to "no_gain", "waiting" to "low_demand")) {
            telemetry.recordTsubasa(
                report.copy(runMarker = marker, turbo = turbo.copy(state = state, reason = reason, bytesUp = 0, bytesDown = 0, metrics = zeroMetrics)),
                sampleOnly = true,
            )
            advanceTimeBy(2_000)
        }
        assertEquals("Benign Turbo state transitions must not trigger immediate HTTPS uploads", 1, batches.size)

        // When transport returns RETRY (engaging 15m backoff), subsequent milestones persist locally
        // without immediately hammering transport.send().
        outcome = SendOutcome.RETRY
        telemetry.recordTsubasa(
            report.copy(runMarker = marker, turbo = turbo.copy(state = "active", reason = "contributing", metrics = metrics)),
            sampleOnly = true,
        )
        advanceTimeBy(1_001)
        assertEquals(2, batches.size)
        // While 15m retry backoff is active, a pathFailure persists locally without bypassing backoff.
        telemetry.recordTsubasa(
            report.copy(runMarker = marker, turbo = turbo.copy(state = "active", reason = "contributing", metrics = metrics.copy(pathFailures = 1, pathError = "timeout"))),
            sampleOnly = true,
        )
        advanceTimeBy(1_001)
        assertEquals("Active retry backoff must not be bypassed by milestone flushes", 2, batches.size)
        telemetry.setEnabled(false)
    }
}
