package com.leviknet.vpn.vpn

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class NetworkChangeCoordinatorTest {
    @Test fun `a missed wifi upgrade must be noticed even when cellular is still usable`() {
        val wifi = UnderlyingNetworkCandidate("wifi", 202L, validated = true, transportRank = 2)
        val cell = UnderlyingNetworkCandidate("cell", 176L, validated = true, transportRank = 1)
        var networks = listOf(cell)
        val check = NetworkBindingCheck<String>({ true }) { selectPreferredUnderlyingNetwork(networks, it) }
        assertFalse(check.needsRecovery(0, "cell", "cell", waking = false))
        networks = listOf(cell, wifi)
        assertEquals("wifi", selectPreferredUnderlyingNetwork(networks, current = "cell"))
        assertTrue(check.needsRecovery(100, "cell", "cell", waking = true))
    }

    @Test fun `wake catches missed Wi-Fi loss without traffic even just after a stats tick`() {
        val wifi = UnderlyingNetworkCandidate("wifi", 202L, validated = true, transportRank = 2)
        val cell = UnderlyingNetworkCandidate("cell", 176L, validated = true, transportRank = 1)
        var networks = listOf(wifi, cell)
        val check = NetworkBindingCheck<String>({ name -> networks.any { it.network == name } }) {
            selectPreferredUnderlyingNetwork(networks, it)
        }
        assertFalse(check.needsRecovery(0, "wifi", "wifi", waking = false))
        networks = listOf(cell) // No onLost, no onAvailable: cellular was already up.
        assertTrue(check.needsRecovery(100, "wifi", "wifi", waking = true))
        assertEquals("cell", selectPreferredUnderlyingNetwork(networks, current = "wifi"))
        assertFalse(check.needsRecovery(5_100, "cell", "cell", waking = false))
    }

    @Test fun `background ticks retry a lost binding and wait across a gap in coverage`() {
        var available = setOf("wifi")
        var reads = 0
        val check = NetworkBindingCheck<String>({ reads++; it in available }) { reads++; available.firstOrNull() }
        repeat(5) { assertFalse(check.needsRecovery(it * 1_000L, "wifi", "wifi", waking = false)) }
        assertEquals(1, reads)
        available = emptySet()
        assertTrue(check.needsRecovery(5_000, "wifi", "wifi", waking = false))
        // A rejected setUnderlyingNetworks must not consume the last chance to recover.
        assertTrue(check.needsRecovery(10_000, "wifi", "wifi", waking = false))
        assertFalse(check.needsRecovery(40_000, null, "wifi", waking = false))
        available = setOf("cell")
        assertTrue(check.needsRecovery(70_000, null, "wifi", waking = false))
        assertTrue(check.needsRecovery(75_000, "cell", "wifi", waking = false))
        assertFalse(check.needsRecovery(80_000, "cell", "cell", waking = false))
    }

    @Test fun `steady binding scans alternatives twice a minute and recovers a missed upgrade`() {
        var scans = 0
        var checks = 0
        val check = NetworkBindingCheck<String>({ checks++; true }) {
            scans++
            if (scans < 3) "cell" else "wifi"
        }
        repeat(60) { assertFalse(check.needsRecovery(it * 1_000L, "cell", "cell", waking = false)) }
        assertEquals(2, scans)
        assertEquals(10, checks)
        assertTrue(check.needsRecovery(60_000L, "cell", "cell", waking = false))
    }

    @Test fun `VK relay ignores repeated carrier updates but reconnects when its DNS changes`() = runTest {
        val admittedDns = "10.45.0.1:53"
        val owner = NetworkChangeCoordinator<Pair<String, String?>>()
        val admitted = requireNotNull(owner.begin(1, "cellular" to admittedDns))
        val work = launch { CompletableDeferred<Unit>().await() }
        owner.track(admitted, work)

        fun carrierUpdate(dns: String) = "cellular" to dns.takeIf {
            usesPhysicalBootstrapDns(TunnelEngineKind.LEVIK_RELAY, smartAutoLive = false)
        }

        // Capability and TCP buffer updates leave the network and resolver unchanged.
        repeat(10) { assertNull(owner.begin(1, carrierUpdate(admittedDns))) }
        assertFalse(work.isCancelled)
        assertTrue(owner.current(admitted))

        val changed = requireNotNull(owner.begin(1, carrierUpdate("10.45.0.2:53")))
        assertTrue(work.isCancelled)
        assertFalse(owner.current(admitted))
        assertTrue(owner.current(changed))
        owner.reset()
    }

    @Test fun `changing wifi target supersedes return while the cellular carrier stays retained`() = runTest {
        val owner = NetworkChangeCoordinator<String?>()
        val first = requireNotNull(owner.begin(1, networkHandoverTarget("cellular", "wifi-a", true)))
        val work = launch { CompletableDeferred<Unit>().await() }
        owner.track(first, work)
        val second = requireNotNull(owner.begin(1, networkHandoverTarget("cellular", "wifi-b", true)))
        assertTrue(work.isCancelled)
        assertTrue(owner.current(second))
        assertEquals("cellular", networkHandoverTarget("cellular", "wifi-b", false))
        owner.reset()
    }

    @Test fun `a settled no-op target can be requested again after a network bounce`() = runTest {
        val owner = NetworkChangeCoordinator<String>()
        val first = requireNotNull(owner.begin(1, "cellular"))
        val noOp = launch { /* The physical network already returned to Wi-Fi before acquiring the lock. */ }
        owner.track(first, noOp)
        noOp.join()
        val second = requireNotNull(owner.begin(1, "cellular"))
        assertNotEquals(first, second)
        assertFalse(owner.current(first))
        owner.reset()
    }

    @Test fun `capability and link updates for same target do not restart handover`() = runTest {
        val owner = NetworkChangeCoordinator<String>()
        val revision = requireNotNull(owner.begin(1, "cellular"))
        val work = launch { CompletableDeferred<Unit>().await() }
        owner.track(revision, work)
        repeat(10) { assertNull(owner.begin(1, "cellular")) }
        assertFalse(work.isCancelled)
        owner.reset()
    }

    @Test fun `returning wifi cancels cellular and late cellular job cannot replace it`() = runTest {
        val owner = NetworkChangeCoordinator<String>()
        val cell = requireNotNull(owner.begin(1, "cellular"))
        val cellular = launch { CompletableDeferred<Unit>().await() }
        owner.track(cell, cellular)
        val wifi = requireNotNull(owner.begin(1, "wifi"))
        assertTrue(cellular.isCancelled)
        val wireless = launch { CompletableDeferred<Unit>().await() }
        owner.track(wifi, wireless)
        val late = launch { CompletableDeferred<Unit>().await() }
        owner.track(cell, late)
        assertTrue(late.isCancelled)
        assertFalse(wireless.isCancelled)
        assertFalse(owner.current(cell))
        owner.reset()
    }

    @Test fun `off invalidates pending work and a new on may reuse same physical network`() = runTest {
        val owner = NetworkChangeCoordinator<String?>()
        val old = requireNotNull(owner.begin(1, null))
        val waiting = launch { CompletableDeferred<Unit>().await() }
        owner.track(old, waiting)
        owner.reset()
        assertTrue(waiting.isCancelled)
        assertFalse(owner.current(old))
        val next = requireNotNull(owner.begin(3, null))
        assertTrue(owner.current(next))
        owner.reset()
    }

    @Test fun `automatic TUIC startup coalesces same-network callbacks before live pool initializes`() = runTest {
        val admittedDns = "10.45.0.1:53"
        val owner = NetworkChangeCoordinator<Pair<String, String?>>()
        val fromXray = requireNotNull(
            owner.begin(
                1,
                "cellular" to admittedDns.takeIf {
                    usesPhysicalBootstrapDns(TunnelEngineKind.XRAY, smartAutoLive = true, automaticRegularCandidate = true)
                },
            ),
        )
        val handoverJob = launch { CompletableDeferred<Unit>().await() }
        owner.track(fromXray, handoverJob)

        // While connect(required = tuic) is running before smartAutoLiveConfig is created,
        // automaticRegularCandidate keeps bootstrap DNS tracking consistent so callbacks coalesce.
        val duringTuicStartup = "cellular" to admittedDns.takeIf {
            usesPhysicalBootstrapDns(TunnelEngineKind.LEVIK_TUIC, smartAutoLive = false, automaticRegularCandidate = true)
        }
        assertNull(owner.begin(1, duringTuicStartup))
        assertFalse(handoverJob.isCancelled)
        assertTrue(owner.current(fromXray))
        owner.reset()
    }

    @Test fun `underlying network selection prevents Wi-Fi and cellular validation ping-pong`() {
        val wifiValidated = UnderlyingNetworkCandidate("wifi", handle = 200L, validated = true, transportRank = 2)
        val wifiUnvalidated = UnderlyingNetworkCandidate("wifi", handle = 200L, validated = false, transportRank = 2)
        val cellValidated = UnderlyingNetworkCandidate("cell", handle = 100L, validated = true, transportRank = 1)
        val cellUnvalidated = UnderlyingNetworkCandidate("cell", handle = 100L, validated = false, transportRank = 1)

        // Cold start chooses validated higher-priority transport.
        assertEquals("wifi", selectPreferredUnderlyingNetwork(listOf(cellValidated, wifiValidated)))

        // Healthy Wi-Fi stays active even if Android temporarily drops NET_CAPABILITY_VALIDATED.
        assertEquals(
            "wifi",
            selectPreferredUnderlyingNetwork(listOf(wifiUnvalidated, cellValidated), current = "wifi", currentHealthy = true),
        )

        // Once the tunnel over unvalidated Wi-Fi actually fails, fail over to validated cellular.
        assertEquals(
            "cell",
            selectPreferredUnderlyingNetwork(listOf(wifiUnvalidated, cellValidated), current = "wifi", currentHealthy = false),
        )

        // Never jump from a present cellular network to an unvalidated Wi-Fi network.
        assertEquals(
            "cell",
            selectPreferredUnderlyingNetwork(listOf(wifiUnvalidated, cellUnvalidated), current = "cell", currentHealthy = true),
        )
        assertEquals(
            "cell",
            selectPreferredUnderlyingNetwork(listOf(wifiUnvalidated, cellUnvalidated), current = "cell", currentHealthy = false),
        )

        // Upgrade from cellular to Wi-Fi once Wi-Fi is actually validated.
        assertEquals(
            "wifi",
            selectPreferredUnderlyingNetwork(listOf(wifiValidated, cellValidated), current = "cell", currentHealthy = true),
        )

        // If the current network disappears (onLost), immediately fall back to the remaining candidate.
        assertEquals(
            "cell",
            selectPreferredUnderlyingNetwork(listOf(cellValidated), current = "wifi", currentHealthy = true),
        )
        assertEquals(
            "cell",
            selectPreferredUnderlyingNetwork(listOf(cellUnvalidated), current = "wifi", currentHealthy = true),
        )
    }

    @Test fun `underlying network selection breaks equal-rank ties deterministically and keeps current`() {
        val sim1 = UnderlyingNetworkCandidate("sim1", handle = 101L, validated = true, transportRank = 1)
        val sim2 = UnderlyingNetworkCandidate("sim2", handle = 102L, validated = true, transportRank = 1)

        // Regardless of ConnectivityManager.allNetworks ordering, stick to the live current network.
        assertEquals("sim1", selectPreferredUnderlyingNetwork(listOf(sim2, sim1), current = "sim1", currentHealthy = true))
        assertEquals("sim2", selectPreferredUnderlyingNetwork(listOf(sim1, sim2), current = "sim2", currentHealthy = true))

        // Cold start tie-break is deterministic regardless of iteration order.
        assertEquals(
            selectPreferredUnderlyingNetwork(listOf(sim1, sim2)),
            selectPreferredUnderlyingNetwork(listOf(sim2, sim1)),
        )
    }

    @Test fun `immediate loss supersedes a debounced handover to the same target`() = runTest {
        val owner = NetworkChangeCoordinator<String>()
        val debounced = requireNotNull(owner.begin(1, "cell", immediate = false))
        val sleeping = launch { CompletableDeferred<Unit>().await() }
        owner.track(debounced, sleeping)

        // Another callback while still debounced coalesces.
        assertNull(owner.begin(1, "cell", immediate = false))
        assertFalse(sleeping.isCancelled)

        // When the old network is actually lost, immediate=true supersedes the debounce immediately.
        val urgent = requireNotNull(owner.begin(1, "cell", immediate = true))
        assertTrue(sleeping.isCancelled)
        assertTrue(owner.current(urgent))
        owner.reset()
    }

    @Test fun `post-debounce executing handover coalesces immediate callbacks and ignores cancelPendingDebounce`() = runTest {
        val owner = NetworkChangeCoordinator<String>()
        val revision = requireNotNull(owner.begin(1, "wifi", immediate = false))
        val executing = launch { CompletableDeferred<Unit>().await() }
        owner.track(revision, executing)

        // Debounce elapsed: handover is now actively running stopConnection/connect.
        assertTrue(owner.commitDebounce(revision))

        // Routine callbacks once coreRunning=false (immediate=true) must coalesce instead of self-cancelling.
        assertNull(owner.begin(1, "wifi", immediate = true))
        assertFalse(executing.isCancelled)
        assertTrue(owner.current(revision))

        // cancelPendingDebounce must never cancel an already-executing handover.
        owner.cancelPendingDebounce()
        assertFalse(executing.isCancelled)
        assertTrue(owner.current(revision))
        owner.reset()
    }

    @Test fun `cancelPendingDebounce cancels only a sleeping debounce and respects expectedRevision`() = runTest {
        val owner = NetworkChangeCoordinator<String>()
        val first = requireNotNull(owner.begin(1, "wifi", immediate = false))
        val sleepingFirst = launch { CompletableDeferred<Unit>().await() }
        owner.track(first, sleepingFirst)

        val second = requireNotNull(owner.begin(1, "cell", immediate = false))
        assertTrue(sleepingFirst.isCancelled)
        val sleepingSecond = launch { CompletableDeferred<Unit>().await() }
        owner.track(second, sleepingSecond)

        // A stale expectedRevision must not cancel the newer debounced target.
        owner.cancelPendingDebounce(expectedRevision = first)
        assertFalse(sleepingSecond.isCancelled)
        assertTrue(owner.current(second))

        // Matching revision cancels the sleeping debounce cleanly.
        owner.cancelPendingDebounce(expectedRevision = second)
        assertTrue(sleepingSecond.isCancelled)
        assertFalse(owner.current(second))
        owner.reset()
    }

    @Test fun `isExecuting distinguishes sleeping debounce from actively running handovers`() = runTest {
        val owner = NetworkChangeCoordinator<String>()
        assertFalse(owner.isExecuting())

        // Sleeping debounce is not yet executing.
        val debounced = requireNotNull(owner.begin(1, "wifi", immediate = false))
        val sleeping = launch { CompletableDeferred<Unit>().await() }
        owner.track(debounced, sleeping)
        assertFalse(owner.isExecuting())

        // Committing the debounce transitions to executing until the tracked job completes.
        assertTrue(owner.commitDebounce(debounced))
        assertTrue(owner.isExecuting())
        sleeping.cancel()
        sleeping.join()
        assertFalse(owner.isExecuting())

        // An immediate handover is executing immediately once tracked, and clears on reset.
        val immediate = requireNotNull(owner.begin(1, "cell", immediate = true))
        val running = launch { CompletableDeferred<Unit>().await() }
        owner.track(immediate, running)
        assertTrue(owner.isExecuting())
        owner.reset()
        assertFalse(owner.isExecuting())
    }
}
