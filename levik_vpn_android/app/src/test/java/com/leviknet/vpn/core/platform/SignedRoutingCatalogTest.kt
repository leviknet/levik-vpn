package com.leviknet.vpn.core.platform

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignedRoutingCatalogTest {
    @Test
    fun `published signed catalog carries exactly the bundled routing rules`() {
        val signed = File("../../config/${SignedRoutingCatalogPolicy.FILE_NAME}")
        val body = signed.readBytes()
        val signature = File("${signed.path}.sig").readText()
        val catalog = SignedRoutingCatalogPolicy.verify(body, signature)!!
        assertEquals(asset("ru_ipv4.cidr") + asset("ru_ipv6.cidr"), catalog.russianCidrs)
        assertEquals(asset("lte_whitelist_ipv4.cidr"), catalog.lteIpv4)
        assertEquals(asset("lte_whitelist_domains.txt").map { "domain:$it" }, catalog.lteDomains)
        assertNull(SignedRoutingCatalogPolicy.verify(body + byteArrayOf(10), signature))
        assertFalse(catalog.usableAt(catalog.expiresAt))
    }

    @Test
    fun `rejects private networks broad matches and malformed prefixes`() {
        for (value in listOf("8.8.8.0/24", "77.88.8.8/32")) assertTrue(value, SignedRoutingCatalogPolicy.publicIpv4(value))
        for (value in listOf("0.0.0.0/0", "8.8.8.1/24", "010.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10",
            "172.16.0.0/12", "192.168.0.0/16", "192.0.2.0/24", "224.0.0.0/4", "128.0.0.0/1")) {
            assertFalse(value, SignedRoutingCatalogPolicy.publicIpv4(value))
        }
        assertTrue(SignedRoutingCatalogPolicy.publicIpv6("2a00:1450::/32"))
        for (value in listOf("::/0", "::ffff:7f00:1/128", "fc00::/7", "fe80::/10", "2001:db8::/32",
            "2a00:1450::1/32", "2a00:1450::%en0/32", "ff00::/8")) {
            assertFalse(value, SignedRoutingCatalogPolicy.publicIpv6(value))
        }
    }

    private fun asset(name: String): List<String> = File("src/main/assets/$name").readLines().map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith('#') }
}
