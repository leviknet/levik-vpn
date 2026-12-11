package com.leviknet.vpn.core.network

import com.leviknet.vpn.core.platform.DiagnoseReport
import com.leviknet.vpn.core.platform.DiagnoseService
import com.leviknet.vpn.core.platform.DiagnosisInput
import com.leviknet.vpn.core.platform.DiagnosisPolicy
import com.leviknet.vpn.core.platform.LocalNetwork
import com.leviknet.vpn.core.platform.Verdict
import com.leviknet.vpn.core.platform.VerdictAction
import com.leviknet.vpn.core.platform.VpnPhase
import com.leviknet.vpn.vpn.ServiceRouteProfile
import com.leviknet.vpn.vpn.ServiceRouteRule
import com.leviknet.vpn.vpn.ServiceRouteTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceCheckTest {
    @Test fun telemetryConsentIsRequiredAtStartAndAtSubmission() {
        assertFalse(canSendDiagnosticsStats(false) { true })
        assertFalse(canSendDiagnosticsStats(true) { false })
        assertTrue(canSendDiagnosticsStats(true) { true })
    }

    @Test fun refusalsAreNotConnectivityFailures() {
        assertEquals(ServiceResult.ANSWERED, serviceResult(204))
        assertEquals(ServiceResult.ANSWERED, serviceResult(302))
        for (code in listOf(401, 403, 429, 503)) assertEquals(ServiceResult.REFUSED, serviceResult(code))
        assertEquals(ServiceResult.NO_RESPONSE, serviceResult(null))
        assertEquals(ServiceResult.UNKNOWN, serviceResult(-1))
    }

    @Test fun customCheckAcceptsOnlyAHostname() {
        assertEquals("www.example.org", diagnosticHost("WWW.Example.org"))
        assertEquals("xn--e1afmkfd.xn--p1ai", diagnosticHost("пример.рф"))
        for (value in listOf("localhost", "my.home", "my.router.local", "a.lan", "127.0.0.1", "::1",
            "host.example.org:443", "https://example.org", "user@example.org", "example.org/path", "example.org?x=3",
            "example.org#fragment", "abc", "a".repeat(256))) assertNull(value, diagnosticHost(value))
    }

    @Test fun aliasesFollowCatalogAndOneServiceDoesNotOfferGlobalSwitch() {
        val input = DiagnosisInput(LocalNetwork.OK, false, VpnPhase.CONNECTED, null, null, null,
            listOf("chatgpt"), true, null, 0)
        val local = DiagnosisPolicy.verdict(input)
        assertEquals(Verdict.SERVICE_VIA_VPN, local.verdict)
        assertEquals(VerdictAction.NONE, local.action)
        val incident = DiagnoseReport(services = listOf(DiagnoseService("openai", "ChatGPT", "outage")))
        assertEquals(Verdict.SERVICE_DOWN_EVERYWHERE, DiagnosisPolicy.verdict(input.copy(report = incident)).verdict)
    }

    @Test fun matchOnlySpecificRulesForTheCheckedSite() {
        val target = ServiceRouteTarget("country", "DE")
        val profile = ServiceRouteProfile(1, 1, "a".repeat(64), listOf(
            ServiceRouteRule("a", listOf("full:chatgpt.com", "domain:youtube.com"), target, ServiceRouteTarget("block"), "service", "Test"),
        ), emptyList())
        assertEquals(target, profile.ruleForDiagnostic("www.youtube.com")?.route)
        assertEquals(target, profile.ruleForDiagnostic("chatgpt.com")?.route)
        assertNull(profile.ruleForDiagnostic("notyoutube.com"))
        assertNull(profile.ruleForDiagnostic("sub.chatgpt.com"))
    }

    @Test fun supportSummaryDropsPrivateDetailAndErrors() {
        val report = DiagnosticReport("1", "Android 15", "PrivateModel", "CONNECTED", "PrivateServer", null,
            listOf(DiagnosticServiceCheck("youtube", "YouTube", "https://private.org", false, null, null, "Private details")),
            "time")
        val summary = report.supportSummary()
        assertTrue(summary.contains("YouTube"))
        assertTrue(summary.contains("NO_RESPONSE"))
        assertFalse(summary.contains("private", ignoreCase = true))
    }
}
