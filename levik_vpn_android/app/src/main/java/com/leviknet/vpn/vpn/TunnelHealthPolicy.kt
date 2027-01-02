package com.leviknet.vpn.vpn

import kotlin.random.Random

internal enum class TunnelHealthAssessment {
    HEALTHY,
    GRACE_PERIOD,
    DEGRADED,
    UNHEALTHY,
}

internal data class TunnelHealthDecision(
    val assessment: TunnelHealthAssessment,
    val consecutiveFailures: Int,
)

/**
 * Stateful protection against failover loops caused by transient carrier and probe failures.
 * Time is supplied by the caller so the policy remains deterministic and unit-testable.
 */
internal class TunnelHealthPolicy(
    private val requiredFailureRounds: Int = 3,
    private val networkGraceMs: Long = 20_000L,
    private val recoveryCooldownMs: Long = 5 * 60_000L,
    private val candidateBackoffMs: Long = 15 * 60_000L,
) {
    private var consecutiveFailures = 0
    private var graceUntilMs = Long.MIN_VALUE
    private var lastRecoveryAtMs = Long.MIN_VALUE
    private val candidateBackoffUntilMs = mutableMapOf<String, Long>()

    init {
        require(requiredFailureRounds > 0)
        require(networkGraceMs >= 0L)
        require(recoveryCooldownMs >= 0L)
        require(candidateBackoffMs >= 0L)
    }

    @Synchronized
    fun onTunnelStarted(nowMs: Long) {
        consecutiveFailures = 0
        graceUntilMs = saturatedAdd(nowMs, networkGraceMs)
    }

    @Synchronized
    fun onUnderlyingNetworkChanged(nowMs: Long) {
        consecutiveFailures = 0
        graceUntilMs = saturatedAdd(nowMs, networkGraceMs)
        candidateBackoffUntilMs.clear()
    }

    @Synchronized
    fun evaluateProbe(success: Boolean, nowMs: Long): TunnelHealthDecision {
        if (success) {
            consecutiveFailures = 0
            return TunnelHealthDecision(TunnelHealthAssessment.HEALTHY, 0)
        }
        if (nowMs < graceUntilMs) {
            consecutiveFailures = 0
            return TunnelHealthDecision(TunnelHealthAssessment.GRACE_PERIOD, 0)
        }

        consecutiveFailures += 1
        val reportedFailures = consecutiveFailures
        val assessment = if (consecutiveFailures >= requiredFailureRounds) {
            consecutiveFailures = 0
            TunnelHealthAssessment.UNHEALTHY
        } else {
            TunnelHealthAssessment.DEGRADED
        }
        return TunnelHealthDecision(assessment, reportedFailures)
    }

    @Synchronized
    fun canStartRecovery(nowMs: Long): Boolean =
        lastRecoveryAtMs == Long.MIN_VALUE || nowMs - lastRecoveryAtMs >= recoveryCooldownMs

    @Synchronized
    fun recordRecovery(nowMs: Long) {
        lastRecoveryAtMs = nowMs
        consecutiveFailures = 0
    }

    @Synchronized
    fun markCandidateFailed(serverId: String, nowMs: Long) {
        candidateBackoffUntilMs[serverId] = saturatedAdd(nowMs, candidateBackoffMs)
    }

    @Synchronized
    fun markCandidateHealthy(serverId: String) {
        candidateBackoffUntilMs.remove(serverId)
    }

    @Synchronized
    fun isCandidateEligible(serverId: String, nowMs: Long): Boolean {
        candidateBackoffUntilMs.entries.removeAll { it.value <= nowMs }
        return candidateBackoffUntilMs[serverId]?.let { nowMs >= it } ?: true
    }

    @Synchronized
    fun reset() {
        consecutiveFailures = 0
        graceUntilMs = Long.MIN_VALUE
        lastRecoveryAtMs = Long.MIN_VALUE
        candidateBackoffUntilMs.clear()
    }

    private fun saturatedAdd(value: Long, increment: Long): Long =
        if (value > Long.MAX_VALUE - increment) Long.MAX_VALUE else value + increment
}

/**
 * Delay before the next health probe. After a failed round the tunnel is
 * re-checked within seconds, so a dead one is replaced in about half a minute
 * instead of waiting for a steady-state interval. Consecutive healthy rounds
 * progressively back off (up to 4–5 min on unmetered, 8–10 min on metered)
 * to avoid pinning cellular radios in RRC_CONNECTED while idle.
 */
internal fun autoHealingDelayMs(
    failedRounds: Int,
    random: Random = Random.Default,
    healthyRounds: Int = 0,
    metered: Boolean = false,
): Long = when {
    failedRounds > 0 -> random.nextLong(AUTO_HEALING_RECHECK_MIN_MS, AUTO_HEALING_RECHECK_MAX_MS + 1)
    healthyRounds >= 4 -> if (metered) {
        random.nextLong(AUTO_HEALING_STEADY_METERED_MIN_MS, AUTO_HEALING_STEADY_METERED_MAX_MS + 1)
    } else {
        random.nextLong(AUTO_HEALING_STEADY_UNMETERED_MIN_MS, AUTO_HEALING_STEADY_UNMETERED_MAX_MS + 1)
    }
    healthyRounds >= 2 -> if (metered) {
        random.nextLong(AUTO_HEALING_WARM_METERED_MIN_MS, AUTO_HEALING_WARM_METERED_MAX_MS + 1)
    } else {
        random.nextLong(AUTO_HEALING_WARM_UNMETERED_MIN_MS, AUTO_HEALING_WARM_UNMETERED_MAX_MS + 1)
    }
    else -> random.nextLong(AUTO_HEALING_MIN_INTERVAL_MS, AUTO_HEALING_MAX_INTERVAL_MS + 1)
}

internal enum class AutoHealingPassiveResult {
    ACTIVE_PROBE_REQUIRED,
    PASSIVE_ACTIVE_RX,
    PASSIVE_IDLE_ZERO_TX,
}

/**
 * Determines whether the current auto-healing round can skip an active HTTPS probe.
 * - Any failure round, pending auto-fallback, or uncleared freeze/validation-loss suspicion
 *   always requires an active probe.
 * - Active traffic with recent RX progress skips up to [maxActiveRxSkips] consecutive rounds.
 * - After initial verification ([steadyHealthyRounds] >= 1) on a validated network with zero or
 *   negligible TX ([txSinceLastCheck] <= [idleMaxTxBytes]), the tunnel is idle and does not wake
 *   the radio just to send keepalive HTTP probes; any real outbound traffic or freeze suspicion
 *   triggers an active check.
 */
internal fun evaluateAutoHealingPassiveHealth(
    failedRounds: Int,
    pendingAutoFallback: Boolean,
    consecutiveActiveRxSkips: Int,
    rxSinceLastCheck: Long,
    txSinceLastCheck: Long,
    lastRxProgressAtMs: Long,
    lastHealthyProbeAtMs: Long,
    lastFreezeSuspectedAtMs: Long,
    nowMs: Long,
    networkValidated: Boolean,
    steadyHealthyRounds: Int,
    passiveWindowMs: Long = AUTO_HEALING_DEFAULT_PASSIVE_WINDOW_MS,
    passiveMinRxBytes: Long = AUTO_HEALING_DEFAULT_PASSIVE_MIN_RX_BYTES,
    maxActiveRxSkips: Int = AUTO_HEALING_DEFAULT_MAX_PASSIVE_SKIPS,
    idleMaxTxBytes: Long = AUTO_HEALING_DEFAULT_IDLE_MAX_TX_BYTES,
): AutoHealingPassiveResult {
    if (failedRounds > 0 || pendingAutoFallback) return AutoHealingPassiveResult.ACTIVE_PROBE_REQUIRED
    val latestHealthyEvidenceMs = maxOf(lastRxProgressAtMs, lastHealthyProbeAtMs)
    if (lastFreezeSuspectedAtMs > 0L && lastFreezeSuspectedAtMs >= latestHealthyEvidenceMs) {
        return AutoHealingPassiveResult.ACTIVE_PROBE_REQUIRED
    }
    val activeRxHealthy = consecutiveActiveRxSkips < maxActiveRxSkips &&
        rxSinceLastCheck >= passiveMinRxBytes &&
        lastRxProgressAtMs > lastFreezeSuspectedAtMs &&
        nowMs - lastRxProgressAtMs <= passiveWindowMs
    if (activeRxHealthy) return AutoHealingPassiveResult.PASSIVE_ACTIVE_RX
    if (steadyHealthyRounds >= 1 && networkValidated && txSinceLastCheck <= idleMaxTxBytes) {
        return AutoHealingPassiveResult.PASSIVE_IDLE_ZERO_TX
    }
    return AutoHealingPassiveResult.ACTIVE_PROBE_REQUIRED
}

internal fun autoHealingScreenOnMinDelayMs(normalWaitMs: Long): Long =
    minOf(normalWaitMs.coerceAtLeast(0L), AUTO_HEALING_SCREEN_ON_MIN_DELAY_CAP_MS)

internal fun nextAutoHealingSteadyHealthyRounds(
    currentRounds: Int,
    passiveResult: AutoHealingPassiveResult,
): Int = when (passiveResult) {
    AutoHealingPassiveResult.PASSIVE_ACTIVE_RX -> (currentRounds + 1).coerceAtMost(10)
    // Idle 0-TX rounds prove no TX failure, not fresh end-to-end tunnel liveness; keep
    // steadyHealthyRounds capped at 1 so unlocking into light traffic never waits 4–10m.
    AutoHealingPassiveResult.PASSIVE_IDLE_ZERO_TX -> currentRounds.coerceAtMost(1)
    AutoHealingPassiveResult.ACTIVE_PROBE_REQUIRED -> currentRounds
}

private const val AUTO_HEALING_MIN_INTERVAL_MS = 25_000L
private const val AUTO_HEALING_MAX_INTERVAL_MS = 45_000L
private const val AUTO_HEALING_WARM_UNMETERED_MIN_MS = 90_000L
private const val AUTO_HEALING_WARM_UNMETERED_MAX_MS = 120_000L
private const val AUTO_HEALING_WARM_METERED_MIN_MS = 120_000L
private const val AUTO_HEALING_WARM_METERED_MAX_MS = 180_000L
private const val AUTO_HEALING_STEADY_UNMETERED_MIN_MS = 4 * 60_000L
private const val AUTO_HEALING_STEADY_UNMETERED_MAX_MS = 5 * 60_000L
private const val AUTO_HEALING_STEADY_METERED_MIN_MS = 8 * 60_000L
private const val AUTO_HEALING_STEADY_METERED_MAX_MS = 10 * 60_000L
private const val AUTO_HEALING_RECHECK_MIN_MS = 8_000L
private const val AUTO_HEALING_RECHECK_MAX_MS = 12_000L
private const val AUTO_HEALING_DEFAULT_PASSIVE_WINDOW_MS = 45_000L
private const val AUTO_HEALING_DEFAULT_PASSIVE_MIN_RX_BYTES = 4 * 1024L
private const val AUTO_HEALING_DEFAULT_MAX_PASSIVE_SKIPS = 4
private const val AUTO_HEALING_DEFAULT_IDLE_MAX_TX_BYTES = 2 * 1024L
private const val AUTO_HEALING_SCREEN_ON_MIN_DELAY_CAP_MS = 45_000L
