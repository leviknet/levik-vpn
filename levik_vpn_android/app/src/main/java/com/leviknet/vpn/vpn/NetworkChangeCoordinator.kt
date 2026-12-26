package com.leviknet.vpn.vpn

import kotlinx.coroutines.Job

/** A retained cellular carrier is not the target when returning to Wi-Fi. */
internal fun <T> networkHandoverTarget(selected: T?, preferred: T?, returningToRegular: Boolean): T? =
    if (returningToRegular) preferred else selected

/** Check the actual binding even when Android delivered no network callback or traffic. */
internal class NetworkBindingCheck<T : Any>(
    private val isUsable: (T) -> Boolean,
    private val preferred: (T?) -> T?,
) {
    private var lastCheckMs: Long? = null
    private var lastScanMs: Long? = null

    @Synchronized
    fun needsRecovery(nowMs: Long, current: T?, bound: T?, waking: Boolean): Boolean {
        // Traffic stats can tick every second. A screen-on or Doze exit must not wait.
        if (!waking && lastCheckMs?.let { nowMs - it < 5_000L } == true) return false
        lastCheckMs = nowMs
        if (current != null && current != bound) return true
        // Most ticks need a single local capability lookup, not a scan of all radios.
        if (!waking && current != null && lastScanMs?.let { nowMs - it < 30_000L } == true) {
            return !isUsable(current)
        }
        lastScanMs = nowMs
        // A live cellular binding can outlast the callback that announced validated Wi-Fi.
        // With no coverage the old core may stay bound as a traffic barrier.
        return preferred(current) != current
    }
}

/** Capability/link callbacks for one target share work; only the latest physical target owns it. */
internal class NetworkChangeCoordinator<T> {
    private var revision = 0L
    private var request: Pair<Long, T>? = null
    private var debouncing = false
    private var job: Job? = null

    /**
     * Starts or coalesces a handover for ([generation], [target]).
     * Repeated callbacks for the same target coalesce while work is active, except that an
     * [immediate] callback supersedes a still-sleeping debounced handover. Once [commitDebounce]
     * marks the handover as actively executing, subsequent [immediate] callbacks coalesce too.
     */
    @Synchronized fun begin(generation: Long, target: T, immediate: Boolean = true): Long? {
        if (request == (generation to target) && job?.isCompleted != true) {
            if (!debouncing || !immediate) return null
        }
        request = generation to target
        debouncing = !immediate
        revision++
        job?.cancel()
        job = null
        return revision
    }

    /** Marks a debounced revision as executing so urgent same-target callbacks coalesce cleanly. */
    @Synchronized fun commitDebounce(value: Long): Boolean {
        if (value != revision || request == null) return false
        debouncing = false
        return true
    }

    /** Cancels only a still-sleeping debounced handover, never an executing connect/reconnect. */
    @Synchronized fun cancelPendingDebounce(expectedRevision: Long? = null) {
        if (!debouncing) return
        if (expectedRevision != null && expectedRevision != revision) return
        revision++
        request = null
        debouncing = false
        job?.cancel()
        job = null
    }

    /** True when a non-debounced (or already-committed) handover is still running. */
    @Synchronized fun isExecuting(): Boolean = request != null && !debouncing && job?.isCompleted != true

    @Synchronized fun hasPendingHandover(): Boolean = request != null && job?.isCompleted != true

    @Synchronized fun current(value: Long): Boolean = value == revision && request != null

    @Synchronized fun track(value: Long, next: Job) {
        if (current(value)) job = next else next.cancel()
    }

    @Synchronized fun reset() {
        revision++
        request = null
        debouncing = false
        job?.cancel()
        job = null
    }
}
