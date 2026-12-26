package com.leviknet.vpn.core.network

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WhitelistDetectorTest {
    private val catalog = AllowlistProbeCatalog.BUILT_IN.probesFor(null)

    private fun answer(site: AllowlistProbe, outcome: WhitelistProbeOutcome, candidate: Boolean = false) =
        WhitelistProbeDiagnostic(site.id, site.domestic, outcome, 20, 0,
            if (outcome == WhitelistProbeOutcome.OK) 200 else null, candidate)

    @Test
    fun `open internet cancels slow transfers and skips domestic requests`() = runTest {
        var domesticRequests = 0
        var cancelled = 0
        val slow = catalog.filterNot { it.domestic }.take(2)
        val round = measureWhitelistRound(catalog, emptyList(), fullReport = false) { site, _ ->
            if (site.domestic) domesticRequests++
            if (site in slow) {
                try { delay(6_000) } finally { cancelled++ }
            }
            answer(site, WhitelistProbeOutcome.OK)
        }
        assertEquals(WhitelistMode.INACTIVE, round.mode)
        assertEquals(0, domesticRequests)
        assertEquals(2, cancelled)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `site errors and DNS outages are not transfer blocking evidence`() = runTest {
        for (outcome in listOf(WhitelistProbeOutcome.HTTP, WhitelistProbeOutcome.DNS,
            WhitelistProbeOutcome.TLS, WhitelistProbeOutcome.SHORT_BODY, WhitelistProbeOutcome.OTHER)) {
            val round = measureWhitelistRound(catalog, emptyList(), fullReport = false) { site, _ ->
                answer(site, if (site.domestic) WhitelistProbeOutcome.OK else outcome)
            }
            assertEquals(outcome.name, WhitelistMode.UNKNOWN, round.mode)
        }
    }

    @Test
    fun `domestic server errors do not prove a healthy domestic network`() = runTest {
        val round = measureWhitelistRound(catalog, emptyList(), fullReport = false) { site, _ ->
            if (site.domestic) answer(site, WhitelistProbeOutcome.OK).copy(httpStatus = 503)
            else answer(site, WhitelistProbeOutcome.CONNECT)
        }
        assertEquals(WhitelistMode.UNKNOWN, round.mode)
    }

    @Test
    fun `anonymous map preserves every outcome but candidates do not vote`() = runTest {
        val extras = List(4) { AllowlistProbe("candidate-$it", "https://example.org", false, 32_768) }
        val round = measureWhitelistRound(catalog, extras, fullReport = true) { site, candidate ->
            answer(site, if (candidate || site.domestic) WhitelistProbeOutcome.OK else WhitelistProbeOutcome.READ, candidate)
        }
        assertEquals(WhitelistMode.ACTIVE, round.mode)
        assertEquals(catalog.size + extras.size, round.probes.size)
        assertEquals(4, round.probes.count { it.candidate })
    }

    @Test
    fun `two independent rounds are required before the first active warning`() = runTest {
        val starts = mutableListOf<Long>()
        val round = confirmedWhitelistRound(false, { true }) {
            starts += currentTime
            measureWhitelistRound(catalog, emptyList(), fullReport = false) { site, _ ->
                answer(site, if (site.domestic) WhitelistProbeOutcome.OK else WhitelistProbeOutcome.DEADLINE)
            }
        }
        assertEquals(WhitelistMode.ACTIVE, round.mode)
        assertEquals(listOf(0L, 6_000L), starts)
    }

    @Test
    fun `a transient bad round or a network switch cannot become a warning`() = runTest {
        var count = 0
        val recovered = confirmedWhitelistRound(false, { true }) {
            WhitelistRound(if (count++ == 0) WhitelistMode.ACTIVE else WhitelistMode.INACTIVE, emptyList())
        }
        assertEquals(WhitelistMode.INACTIVE, recovered.mode)
        val before = currentTime
        count = 0
        val switched = confirmedWhitelistRound(false, { currentTime == before }) {
            count++
            WhitelistRound(WhitelistMode.ACTIVE, emptyList())
        }
        assertEquals(WhitelistMode.UNKNOWN, switched.mode)
        assertEquals(1, count)
        assertTrue(switched.probes.isEmpty())
    }

    @Test
    fun `a recent confirmed observation does not double every routine scan`() = runTest {
        var rounds = 0
        val result = confirmedWhitelistRound(true, { true }) {
            rounds++
            WhitelistRound(WhitelistMode.ACTIVE, emptyList())
        }
        assertEquals(WhitelistMode.ACTIVE, result.mode)
        assertEquals(1, rounds)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `two answers from eight domestic sites are not evidence of a working local network`() {
        val results = probes(
            domestic = listOf(true, true) + List(6) { false },
            external = List(5) { false },
        )
        assertEquals(WhitelistMode.UNKNOWN, classifyWhitelistMode(results))
    }

    @Test
    fun `detects allow-list mode only when domestic sites work and external sites do not`() {
        val results = probes(
            domestic = listOf(true, true, false, false),
            external = listOf(false, false, false, false, false),
        )

        assertEquals(WhitelistMode.ACTIVE, classifyWhitelistMode(results))
    }

    @Test
    fun `detects allow-list mode with all 4 domestic sites working and 0 external`() {
        val results = probes(
            domestic = listOf(true, true, true, true),
            external = listOf(false, false, false, false),
        )

        assertEquals(WhitelistMode.ACTIVE, classifyWhitelistMode(results))
    }

    @Test
    fun `detects allow-list mode with at least 2 domestic sites working and 0 external`() {
        val results = probes(
            domestic = listOf(true, true, false, false),
            external = listOf(false, false, false, false),
        )

        assertEquals(WhitelistMode.ACTIVE, classifyWhitelistMode(results))
    }

    @Test
    fun `normal internet is not classified as allow-list mode`() {
        val results = probes(
            domestic = listOf(true, true, true, true),
            external = listOf(true, true, true, true, true),
        )

        assertEquals(WhitelistMode.INACTIVE, classifyWhitelistMode(results))
    }

    @Test
    fun `one foreign site behind an operator-hosted CDN cache does not hide allow-lists`() {
        val results = probes(
            domestic = listOf(true, true, true, true),
            external = listOf(false, true, false, false, false),
        )

        assertEquals(WhitelistMode.ACTIVE, classifyWhitelistMode(results))
    }

    @Test
    fun `two reachable foreign sites out of five stay unknown`() {
        val results = probes(
            domestic = listOf(true, true, true, true),
            external = listOf(false, true, false, true, false),
        )

        assertEquals(WhitelistMode.UNKNOWN, classifyWhitelistMode(results))
    }

    @Test
    fun `most foreign sites delivering mark mode as inactive`() {
        val results = probes(
            domestic = listOf(true, true, true, true),
            external = listOf(true, true, false, true, false),
        )

        assertEquals(WhitelistMode.INACTIVE, classifyWhitelistMode(results))
    }

    @Test
    fun `open internet stays inactive even when domestic probes time out`() {
        val results = probes(
            domestic = listOf(false, false, true, false),
            external = listOf(true, true, true, false, true),
        )

        assertEquals(WhitelistMode.INACTIVE, classifyWhitelistMode(results))
    }

    @Test
    fun `complete outage remains unknown instead of producing a false warning`() {
        val results = probes(
            domestic = listOf(false, false, false, false),
            external = listOf(false, false, false, false, false),
        )

        assertEquals(WhitelistMode.UNKNOWN, classifyWhitelistMode(results))
    }

    @Test
    fun `single domestic site reachable without external remains unknown`() {
        val results = probes(
            domestic = listOf(true, false, false, false),
            external = listOf(false, true, false, false, false),
        )

        assertEquals(WhitelistMode.UNKNOWN, classifyWhitelistMode(results))
    }

    @Test
    fun `insufficient probes return unknown`() {
        val results = probes(
            domestic = listOf(true, true, true, true),
            external = listOf(false, false, false),
        )

        assertEquals(WhitelistMode.UNKNOWN, classifyWhitelistMode(results))
    }

    private fun probes(
        domestic: List<Boolean>,
        external: List<Boolean>,
    ): List<WhitelistProbeResult> =
        domestic.mapIndexed { index, reachable ->
            WhitelistProbeResult("domestic-$index", domestic = true, reachable = reachable)
        } + external.mapIndexed { index, reachable ->
            WhitelistProbeResult("external-$index", domestic = false, reachable = reachable)
        }
}

