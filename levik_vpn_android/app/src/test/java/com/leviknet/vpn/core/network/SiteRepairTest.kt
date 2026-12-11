package com.leviknet.vpn.core.network

import com.leviknet.vpn.vpn.ServiceRouteState
import com.leviknet.vpn.vpn.ServiceRouteTarget
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SiteRepairTest {
    private val device = "device-0123456789"
    private val id = "62c5a92a-bab6-4263-a6c1-ec4e2eb22546"
    private val phone = RepairDevice(device, true, "android", "applied", 7, 7)
    private val rule = RepairRule(
        id, RepairSubject("service", "openai"), RepairScope("devices", listOf(device)),
        ServiceRouteTarget("country", "DE"), ServiceRouteTarget("block"),
    )
    private val view = RepairSnapshot(
        true, 7, true, listOf(phone), emptyList(), listOf(RepairExit("node", "ordinary", "enabled", "DE")),
        listOf(RepairCatalogItem("openai", listOf("chatgpt.com"))),
    )
    private val next = view.copy(
        revision = 8, rules = listOf(rule),
        devices = listOf(phone.copy(desiredRevision = 8, appliedRevision = 8, routes = listOf(ServiceRouteState(id, "active", "node")))),
    )

    private fun RepairSnapshot.offer() = plan(RepairSite.CHATGPT, "owner", device, setOf("DE"))

    @Test fun requiresCurrentDeviceAndAppliedPolicy() {
        assertNull(view.copy(devices = listOf(phone.copy(current = false))).offer())
        assertNull(view.copy(devices = listOf(phone.copy(appliedRevision = 6))).offer())
        assertNull(view.copy(registryAvailable = false).offer())
        assertNull(view.copy(rules = listOf(rule.copy(subject = RepairSubject("domain", value = "chatgpt.com")))).offer())
        val shared = rule.copy(route = ServiceRouteTarget("direct"), scope = RepairScope("devices", listOf(device, "other")))
        assertNull(view.copy(rules = listOf(shared)).offer())
        assertNull(RepairSite.from("custom"))
    }

    @Test fun checksReceiptAndOnlyResetsThisPhone() {
        val plan = requireNotNull(view.offer())
        assertEquals("openai", plan.site.serviceId)
        val attempt = requireNotNull(next.confirm(plan))
        assertTrue(next.ready(attempt))
        assertFalse(next.copy(exits = emptyList()).ready(attempt))
        val undo = requireNotNull(attempt.undoBody(next))
        assertEquals("reset", undo["op"]?.toString()?.trim('"'))
        assertEquals(plan.applyBody()["rule"]?.jsonObject?.get("scope")?.jsonObject?.get("deviceIds"), undo["deviceIds"])
        assertEquals(undo, attempt.undoBody(next))
    }

    @Test fun restoresPreviousValueAndPreservesConcurrentEdits() {
        val previous = rule.copy(route = ServiceRouteTarget("direct"))
        val plan = requireNotNull(view.copy(rules = listOf(previous)).offer())
        val attempt = requireNotNull(next.confirm(plan))
        val undo = requireNotNull(attempt.undoBody(next))
        assertEquals("direct", undo["rule"]?.jsonObject?.get("route")?.jsonObject?.get("kind")?.toString()?.trim('"'))
        assertNull(attempt.undoBody(next.copy(rules = listOf(previous))))
        assertNull(attempt.undoBody(next.copy(rules = listOf(rule.copy(scope = RepairScope("devices", listOf(device, "other")))))))
    }

    @Test fun distinguishesLteQuotaFromUnknownAndRegularUsage() {
        val sub = SubscriptionSummary("test", "lte_solo", "LTE", "active", traffic = TrafficSummary(5, 5),
            devices = DeviceSummary(0, 1, emptyList()), actions = SubscriptionActions(false, false, false, false, false))
        assertTrue(sub.lteExhausted)
        assertFalse(sub.copy(lteStatus = "unknown").lteExhausted)
        assertFalse(sub.copy(tariffId = "regular").lteExhausted)
        assertTrue(sub.copy(tariffId = "multi", lteStatus = "limited").lteExhausted)
        assertFalse(sub.copy(status = "expired", lteStatus = "limited").lteExhausted)
    }
}
