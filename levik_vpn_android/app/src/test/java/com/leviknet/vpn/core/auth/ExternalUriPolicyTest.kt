package com.leviknet.vpn.core.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalUriPolicyTest {
    @Test
    fun `allows only telegram and correctly bounded leviknet hosts`() {
        assertTrue(ExternalUriPolicy.isAllowedHttpsHost("t.me"))
        assertTrue(ExternalUriPolicy.isAllowedHttpsHost("leviknet.com"))
        assertTrue(ExternalUriPolicy.isAllowedHttpsHost("leviknet.org"))
        assertFalse(ExternalUriPolicy.isAllowedHttpsHost("leviknet.org.evil.test"))
        assertTrue(ExternalUriPolicy.isAllowedHttpsHost("account.leviknet.com"))
        assertTrue(ExternalUriPolicy.isAllowedHttpsHost("ACCOUNT.LEVIKNET.COM"))

        assertFalse(ExternalUriPolicy.isAllowedHttpsHost("notleviknet.com"))
        assertFalse(ExternalUriPolicy.isAllowedHttpsHost("leviknet.com.example.org"))
        assertFalse(ExternalUriPolicy.isAllowedHttpsHost("telegram.me"))
    }

    @Test
    fun `allows well formed secure payment urls after server validation`() {
        assertTrue(
            ExternalUriPolicy.isAllowedPaymentUrl(
                "https://app.platega.io/payment/abc?method=2",
            ),
        )
        assertTrue(
            ExternalUriPolicy.isAllowedPaymentUrl(
                "https://payments.example:443/payment/abc",
            ),
        )

        assertFalse(ExternalUriPolicy.isAllowedPaymentUrl("http://app.platega.io/payment/abc"))
        assertFalse(ExternalUriPolicy.isAllowedPaymentUrl("https:///payment/abc"))
        assertFalse(ExternalUriPolicy.isAllowedPaymentUrl("https://app.platega.io:8443/payment/abc"))
        assertFalse(ExternalUriPolicy.isAllowedPaymentUrl("https://user@app.platega.io/payment/abc"))
        assertFalse(ExternalUriPolicy.isAllowedPaymentUrl("https://app.platega.io/payment/abc#secret"))
    }

    @Test
    fun `canonicalizes only the exact legacy proxy server and preserves port and key`() {
        assertEquals(
            "tg://proxy?secret=fictional_key-1&server=mt.leviknet.org&port=31443",
            ExternalUriPolicy.canonicalFreeProxyUrl("tg://proxy?secret=fictional_key-1&server=MT.LEVIKNET.COM&port=31443"),
        )
    }

    @Test
    fun `leaves other valid proxy hosts intact and rejects malformed links`() {
        val params = "port=31443&secret=fictional_key-1"
        val valid = listOf(
            "tg://proxy?server=mt.leviknet.org&$params",
            "tg://proxy?server=mt.leviknet.com.example&$params",
            "tg://proxy?server=other.example&$params",
        )
        valid.forEach { assertEquals(it, ExternalUriPolicy.canonicalFreeProxyUrl(it)) }

        val invalid = listOf(
            "tg://resolve?domain=levikvpnbot&server=mt.leviknet.com&$params",
            "tg://proxy?server=mt.leviknet.com&$params&server=other.example",
            "tg://proxy?server=mt.leviknet.com&port=65536&secret=fictional_key-1",
            "tg://proxy?server=mt.leviknet.com&$params#fragment",
        )
        invalid.forEach { assertNull(ExternalUriPolicy.canonicalFreeProxyUrl(it)) }
    }
}
