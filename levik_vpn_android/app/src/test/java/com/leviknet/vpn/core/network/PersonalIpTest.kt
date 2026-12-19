package com.leviknet.vpn.core.network

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalIpTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }
    private val available = PersonalIp("available", 349, listOf("NL", "GB"))
    private val active = available.copy(state = "active", country = "NL", address = "192.0.2.1")

    @Test
    fun `only the selected subscription and offered country enter the checkout`() {
        val request = requireNotNull(available.order("owned", "GB", "sbp"))
        assertEquals(
            """{"kind":"personal_ip","subscriptionId":"owned","paymentMethodId":"sbp","country":"GB"}""",
            json.encodeToString(CreateOrderRequest.serializer(), request),
        )
        assertNull(available.order("owned", "US", "sbp"))
        assertNull(available.order("owned", "GB", "other"))
        assertNull(available.copy(countries = listOf("UA")).order("owned", "UA", "crypto"))
        assertNull(available.order("", "GB", "crypto"))
    }

    @Test
    fun `renewal keeps the original country and blocks repeat orders`() {
        val request = requireNotNull(active.order("owned", "NL", "crypto"))
        assertEquals("personal_renew", request.kind)
        assertEquals("NL", request.country)
        assertNull(active.order("owned", "GB", "crypto"))
        assertNull(active.copy(address = null).order("owned", "NL", "crypto"))
        for (blocked in listOf(active.copy(state = "waiting"), active.copy(state = "suspended"),
            active.copy(state = "unknown"), active.copy(refundPending = true))) {
            assertFalse(blocked.canBuy)
            assertFalse(blocked.canRenew)
            assertNull(blocked.order("owned", "NL", "crypto"))
        }
    }

    @Test
    fun `old responses omit the card and large counters round trip without overflow`() {
        val raw = """{"uuid":"owned","tariffId":"basic","title":"Basic","status":"active","traffic":{"usedBytes":0,"limitBytes":1},"devices":{"used":0,"limit":1,"items":[]},"actions":{"renew":true,"rotateKey":false,"revokeDevice":false,"slotAddon":false,"trafficAddon":false}}"""
        assertNull(json.decodeFromString(SubscriptionSummary.serializer(), raw).personalIp)
        val ip = active.copy(usage = PersonalUsage(80_000_000_000, 100_000_000_000, 9, 100, 1800000000, 1790000000))
        val encoded = raw.dropLast(1) + ""","personalIp":""" + json.encodeToString(PersonalIp.serializer(), ip) + "}"
        val subscription = json.decodeFromString(SubscriptionSummary.serializer(), encoded)
        assertEquals(ip, subscription.personalIp)
        assertTrue(ip.canRenew)
    }
}
