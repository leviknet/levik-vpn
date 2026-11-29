package com.leviknet.vpn.core.platform

import com.leviknet.vpn.core.network.EndpointsFetcher
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppAdBlockCatalogTest {
    @get:Rule val folder = TemporaryFolder()
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val from = Instant.parse("2026-11-30T00:00:00Z")

    @Test
    fun `bundled list is signed by the configuration key and exactly matches public artifact`() {
        val name = AppAdBlockCatalogPolicy.FILE_NAME
        val body = File("src/main/assets/$name").readBytes()
        val signature = File("src/main/assets/$name.sig").readText()
        val catalog = AppAdBlockCatalogPolicy.verify(body, signature)!!
        assertTrue(catalog.domains.isNotEmpty())
        val published = File("../../config/$name")
        if (published.isFile) {
            assertArrayEquals(published.readBytes(), body)
            assertEquals(File("${published.path}.sig").readText(), signature)
        }
    }

    @Test
    fun `accepts only the exact signed bounded domain list`() {
        val signed = signed(1, from.plusSeconds(3_600), "ads.example.com")
        val verified = AppAdBlockCatalogPolicy.verify(signed.body, signed.signature, keys.public)!!
        assertEquals(setOf("ads.example.com"), verified.domains)
        assertTrue(verified.usableAt(from))
        assertNull(AppAdBlockCatalogPolicy.verify(signed.body, signed.signature))
        assertNull(AppAdBlockCatalogPolicy.verify(signed.body + byteArrayOf(10), signed.signature, keys.public))
        for (hostname in listOf("foo", "192.0.2.1", "*.example.com", "local.device.local", "https://ads.example.com", "Ad.Example.com")) {
            val invalid = signed(1, from.plusSeconds(3_600), hostname)
            assertNull(AppAdBlockCatalogPolicy.verify(invalid.body, invalid.signature, keys.public))
        }
        val longLived = signed(1, from.plus(Duration.ofDays(181)), "ads.example.com")
        assertNull(AppAdBlockCatalogPolicy.verify(longLived.body, longLived.signature, keys.public))
    }

    @Test
    fun `uses the bundled verified list after expired or corrupted cache and refuses stale mirrors`() {
        val bundled = signed(1, from.plusSeconds(12_000), "bundled.example.com")
        val newer = signed(3, from.plusSeconds(3_600), "new.example.com")
        val older = signed(2, from.plusSeconds(12_000), "stale.example.com")
        val file = File(folder.root, "cache.json")
        var clock = from
        var served = newer
        fun store() = SignedMirroredAssetStore(
            file = file,
            name = AppAdBlockCatalogPolicy.FILE_NAME,
            maxBytes = AppAdBlockCatalogPolicy.MAX_BYTES,
            verify = { AppAdBlockCatalogPolicy.verify(it.body, it.signature, keys.public) },
            sequenceOf = AppAdBlockCatalog::sequence,
            usableAt = AppAdBlockCatalog::usableAt,
            builtIn = { bundled },
            fetcher = EndpointsFetcher { url, _ -> if (url.endsWith(".sig")) served.signature.encodeToByteArray() else served.body },
            configUrls = { listOf("https://example.com/levik-config-v1.json") },
            now = { clock },
        ).also { it.load() }
        val first = store()
        assertEquals(1L, first.current()?.sequence)
        first.refreshIfDue(Duration.ZERO)
        assertEquals(3L, store().current()?.sequence)
        served = older
        clock = from.plusSeconds(4_000)
        val restarted = store()
        restarted.refreshIfDue(Duration.ZERO)
        assertEquals(1L, restarted.current()?.sequence)
        file.writeText(file.readText().replace("signature", "incorrect"))
        assertEquals(1L, store().current()?.sequence)
        clock = from.plusSeconds(13_000)
        assertNull(store().current())
    }

    private fun signed(sequence: Long, expiresAt: Instant, domain: String): SignedCatalog {
        val body = """{"schema":1,"keyId":"levik-config-p256-v1","sequence":$sequence,"issuedAt":"$from","expiresAt":"$expiresAt","domains":["$domain"]}""".encodeToByteArray()
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keys.private)
        signer.update(body)
        return SignedCatalog(body, Base64.getEncoder().encodeToString(signer.sign()))
    }
}
