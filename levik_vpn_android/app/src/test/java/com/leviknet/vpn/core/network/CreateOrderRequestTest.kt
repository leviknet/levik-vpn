package com.leviknet.vpn.core.network

import com.leviknet.vpn.ui.checkoutSubscription
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CreateOrderRequestTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    @Test
    fun `fixed totals apply discounts before the customer share and round up once`() {
        val backup = CatalogPaymentMethod("sbp_backup", "Запасной", 4.0, true)
        val card = CatalogPaymentMethod("card", "Карта", 0.0, true)
        assertTrue(backup.supported && card.supported)
        assertEquals(100, card.total(100))
        assertEquals(104, backup.total(100))
        assertEquals(84, backup.total(100, 20))
        assertEquals(363, backup.total(349))
        assertEquals(4523, backup.total(4349))
        val addon = CatalogAddon("slot_addon", "Слот", true, 49, 1, 0, 59)
        assertEquals(62, backup.total(addon.priceFor("family")))
        assertEquals(51, backup.total(addon.priceFor("regular")))
        val request = CreateOrderRequest("slot_addon", "sub", paymentMethodId = backup.id, expectedAmountRub = 51)
        assertTrue(json.encodeToString(CreateOrderRequest.serializer(), request).contains("\"expectedAmountRub\":51"))
    }

    @Test
    fun `an extra traffic pack is sent as a traffic order with its id`() {
        val request = CreateOrderRequest.of("traffic_addon_50", "sub", null, null, "sbp")
        assertEquals(
            """{"kind":"traffic_addon","subscriptionId":"sub","paymentMethodId":"sbp","addonId":"traffic_addon_50"}""",
            json.encodeToString(CreateOrderRequest.serializer(), request),
        )
    }

    @Test
    fun `the base pack and other orders carry no addon id`() {
        val base = CreateOrderRequest.of("traffic_addon", "sub", null, null, "sbp")
        assertEquals(
            """{"kind":"traffic_addon","subscriptionId":"sub","paymentMethodId":"sbp"}""",
            json.encodeToString(CreateOrderRequest.serializer(), base),
        )
        val slot = CreateOrderRequest.of("slot_addon", "sub", null, null, "sbp")
        assertEquals("slot_addon", slot.kind)
        assertEquals(null, slot.addonId)
    }

    @Test
    fun `only well formed pack ids count as traffic packs`() {
        assertTrue(CreateOrderRequest.isTrafficPack("traffic_addon"))
        assertTrue(CreateOrderRequest.isTrafficPack("traffic_addon_50"))
        assertFalse(CreateOrderRequest.isTrafficPack("slot_addon"))
        assertFalse(CreateOrderRequest.isTrafficPack("traffic_addon_../x"))
        assertEquals("traffic_addon_X", CreateOrderRequest.of("traffic_addon_X", "s", null, null, "sbp").kind)
    }

    @Test
    fun `checkout keeps the same subscription for SBP and crypto`() {
        val owned = SubscriptionSummary(
            uuid = "owned",
            tariffId = "regular",
            title = "Regular",
            status = "expired",
            traffic = TrafficSummary(0, 0),
            devices = DeviceSummary(0, 5, emptyList()),
            actions = SubscriptionActions(true, false, false, false, false),
        )
        val target = checkoutSubscription("regular", listOf(owned))
        for (method in listOf("sbp", "card", "sbp_backup", "crypto")) {
            val request = CreateOrderRequest.of("access_renewal", target?.uuid, "regular", 1, method)
            assertEquals(
                """{"kind":"access_renewal","subscriptionId":"owned","tariffId":"regular","months":1,"paymentMethodId":"$method"}""",
                json.encodeToString(CreateOrderRequest.serializer(), request),
            )
        }
        val trial = owned.copy(
            uuid = "trial", tariffId = "multi",
            actions = owned.actions.copy(renew = false, chooseTariff = true),
        )
        assertEquals("trial", checkoutSubscription("lte_solo", listOf(trial))?.uuid)
        assertNull(checkoutSubscription("family", listOf(trial)))
    }
}
