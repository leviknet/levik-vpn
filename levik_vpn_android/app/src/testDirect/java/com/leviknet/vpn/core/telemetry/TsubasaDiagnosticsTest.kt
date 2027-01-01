package com.leviknet.vpn.core.telemetry

import com.leviknet.vpn.corehost.CoreNativeBridge
import com.leviknet.vpn.corehost.CoreUpdateWorker
import com.leviknet.vpn.corehost.NativeStatsOutput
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
}
