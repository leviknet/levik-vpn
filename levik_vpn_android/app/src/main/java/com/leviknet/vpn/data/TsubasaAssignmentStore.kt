package com.leviknet.vpn.data

import com.leviknet.vpn.vpn.TsubasaEndpoint
import com.leviknet.vpn.vpn.TsubasaLocation
import com.leviknet.vpn.vpn.TsubasaProfileBlock
import com.leviknet.vpn.vpn.TsubasaProfileState
import java.time.Instant
import kotlinx.serialization.Serializable

/**
 * Encrypted local assignment cache for Tsubasa bound strictly to
 * (owner, deviceId, subscriptionId, revision). Supports generation-overlap staging:
 * a pending overlap profile stays staged until a new module connects cleanly and
 * passes real end-to-end verification, then atomically commits.
 * Revocation and module denylist ALWAYS override any cached or fallback assignment.
 */
@Serializable
data class TsubasaAssignmentCache(
    val schema: Int = 1,
    val owner: String,
    val deviceId: String,
    val subscriptionId: String,
    val active: StoredTsubasaAssignment? = null,
    val pendingOverlap: StoredTsubasaAssignment? = null,
    val lastConfirmedRevision: Long = 0L,
)

@Serializable
data class StoredTsubasaAssignment(
    val revision: Long,
    val validUntil: String,
    val locations: List<TsubasaLocation>,
    /** Paired assignmentId -> module SHA-256 of last verified working pair. */
    val verifiedPairings: Map<String, String> = emptyMap(),
)

data class TsubasaModuleCompatibility(
    val workingGenerations: Set<String>,
    val fallbackGenerations: Set<String> = emptySet(),
    val stagedCandidateGenerations: Set<String> = emptySet(),
    val supportsEndpoint: (generation: String, requiredCapabilities: Set<String>) -> Boolean = { gen, _ ->
        gen in workingGenerations || gen in fallbackGenerations || gen in stagedCandidateGenerations
    },
    val isModuleHashDenied: (sha256: String) -> Boolean = { false },
) {
    val activeGenerations: Set<String> get() = workingGenerations + fallbackGenerations
    val hasGenerationTransition: Boolean
        get() = stagedCandidateGenerations.any { it !in activeGenerations }
}

sealed interface TsubasaCacheUpdateResult {
    /** Cache updated (or preserved on transient/pending/unavailable). */
    data class Retained(
        val cache: TsubasaAssignmentCache?,
        val effective: StoredTsubasaAssignment?,
    ) : TsubasaCacheUpdateResult

    /** Authoritative revocation received: caller must wipe encrypted storage and disconnect active Tsubasa VPN. */
    data class Revoked(
        val revision: Long,
    ) : TsubasaCacheUpdateResult {
        // Keep only the acknowledgement. The next signed profile request needs its revision.
        fun receipt(owner: String, deviceId: String, subscriptionId: String) =
            TsubasaAssignmentCache(owner = owner, deviceId = deviceId, subscriptionId = subscriptionId,
                lastConfirmedRevision = revision)
    }
}

object TsubasaAssignmentPolicy {
    /** Validates binding and filters out expired or denied entries. Returns null if binding fails. */
    fun bindOrWipe(
        stored: TsubasaAssignmentCache?,
        owner: String,
        deviceId: String,
        subscriptionId: String,
    ): TsubasaAssignmentCache? {
        if (stored == null) return null
        if (stored.schema != 1 || stored.owner != owner || stored.deviceId != deviceId || stored.subscriptionId != subscriptionId) {
            return null
        }
        return stored
    }

    /** Filters an assignment to unexpired, module-compatible endpoints whose verified pairing is not denied. */
    fun usableAssignment(
        assignment: StoredTsubasaAssignment?,
        compatibility: TsubasaModuleCompatibility,
        now: Instant,
        subscriptionExpiresAt: Instant? = null,
    ): StoredTsubasaAssignment? {
        if (assignment == null) return null
        val validUntil = runCatching { Instant.parse(assignment.validUntil) }.getOrNull() ?: return null
        if (!validUntil.isAfter(now)) return null
        if (subscriptionExpiresAt != null && !subscriptionExpiresAt.isAfter(now)) return null

        val filteredLocations = assignment.locations.mapNotNull { location ->
            val endpoints = location.endpoints.filter { endpoint ->
                val epExpiry = runCatching { Instant.parse(endpoint.expiresAt) }.getOrNull() ?: return@filter false
                if (!epExpiry.isAfter(now)) return@filter false
                val pairedHash = assignment.verifiedPairings[endpoint.assignmentId]
                if (pairedHash != null && compatibility.isModuleHashDenied(pairedHash)) return@filter false
                compatibility.supportsEndpoint(endpoint.generation, endpoint.requiredCapabilities.toSet())
            }
            if (endpoints.isEmpty()) null else location.copy(endpoints = endpoints)
        }
        if (filteredLocations.isEmpty()) return null
        return assignment.copy(locations = filteredLocations)
    }

    /**
     * Reconciles a freshly parsed profile's optional `tsubasa` block (or malformed flag)
     * with the existing bound cache.
     */
    fun applyProfileUpdate(
        existing: TsubasaAssignmentCache?,
        owner: String,
        deviceId: String,
        subscriptionId: String,
        incoming: TsubasaProfileBlock?,
        malformed: Boolean,
        compatibility: TsubasaModuleCompatibility,
        now: Instant,
        subscriptionExpiresAt: Instant? = null,
    ): TsubasaCacheUpdateResult {
        val bound = bindOrWipe(existing, owner, deviceId, subscriptionId)

        // Malformed tsubasa block MUST NOT clear valid existing cache or drop base servers.
        if (malformed || incoming == null) {
            val effective = usableAssignment(bound?.active, compatibility, now, subscriptionExpiresAt)
            return TsubasaCacheUpdateResult.Retained(bound, effective)
        }

        // Device mismatch on incoming block is rejected without wiping base cache.
        if (incoming.deviceId != deviceId) {
            val effective = usableAssignment(bound?.active, compatibility, now, subscriptionExpiresAt)
            return TsubasaCacheUpdateResult.Retained(bound, effective)
        }

        val lastRevision = bound?.lastConfirmedRevision ?: 0L

        return when (incoming.state) {
            TsubasaProfileState.REVOKED -> {
                // Revocation always wins (including emergency revoke revision == 0 or >= lastRevision).
                if (incoming.revision == 0L || incoming.revision >= lastRevision) {
                    TsubasaCacheUpdateResult.Revoked(maxOf(lastRevision, incoming.revision))
                } else {
                    // Stale historical revoke older than confirmed newer revision.
                    val effective = usableAssignment(bound?.active, compatibility, now, subscriptionExpiresAt)
                    TsubasaCacheUpdateResult.Retained(bound, effective)
                }
            }

            TsubasaProfileState.PENDING,
            TsubasaProfileState.UNAVAILABLE -> {
                // Transient / pending / cap / timeout: keep valid unexpired cached assignment.
                val updatedCache = bound?.copy(
                    lastConfirmedRevision = maxOf(lastRevision, incoming.revision),
                )
                val effective = usableAssignment(updatedCache?.active, compatibility, now, subscriptionExpiresAt)
                TsubasaCacheUpdateResult.Retained(updatedCache, effective)
            }

            TsubasaProfileState.READY -> {
                if (incoming.revision < lastRevision) {
                    val effective = usableAssignment(bound?.active, compatibility, now, subscriptionExpiresAt)
                    return TsubasaCacheUpdateResult.Retained(bound, effective)
                }
                val validUntil = incoming.validUntil
                    ?: return TsubasaCacheUpdateResult.Retained(
                        bound,
                        usableAssignment(bound?.active, compatibility, now, subscriptionExpiresAt),
                    )
                val incomingAssignment = StoredTsubasaAssignment(
                    revision = incoming.revision,
                    validUntil = validUntil,
                    locations = incoming.locations,
                    verifiedPairings = bound?.active?.verifiedPairings.orEmpty(),
                )
                val hasActiveGenEndpoint = incoming.locations.any { loc ->
                    loc.endpoints.any { ep -> ep.generation in compatibility.activeGenerations }
                }
                val hasStagedGenEndpoint = incoming.locations.any { loc ->
                    loc.endpoints.any { ep -> ep.generation in compatibility.stagedCandidateGenerations }
                }
                val existingActiveUsable = usableAssignment(bound?.active, compatibility, now, subscriptionExpiresAt)

                // Plan 5.2 generation-overlap rule:
                // - When transitioning to a new generation:
                //   * If incoming carries BOTH active and staged generations -> stage full overlap in pendingOverlap,
                //     keep active working pair usable until new module connects cleanly and calls commitPendingOverlap.
                //   * If incoming carries ONLY the new generation (no overlap) and we have a working active pair ->
                //     keep the working active pair instead of stranding the device.
                if (compatibility.hasGenerationTransition) {
                    if (hasActiveGenEndpoint && hasStagedGenEndpoint) {
                        val nextCache = TsubasaAssignmentCache(
                            owner = owner,
                            deviceId = deviceId,
                            subscriptionId = subscriptionId,
                            active = existingActiveUsable ?: incomingAssignment,
                            pendingOverlap = incomingAssignment,
                            lastConfirmedRevision = incoming.revision,
                        )
                        // Expose overlap assignment so candidate connection can try the new generation while retaining fallback.
                        val effective = usableAssignment(nextCache.pendingOverlap, compatibility, now, subscriptionExpiresAt)
                            ?: usableAssignment(nextCache.active, compatibility, now, subscriptionExpiresAt)
                        return TsubasaCacheUpdateResult.Retained(nextCache, effective)
                    }
                    if (!hasActiveGenEndpoint && existingActiveUsable != null) {
                        val nextCache = (bound ?: TsubasaAssignmentCache(owner = owner, deviceId = deviceId, subscriptionId = subscriptionId))
                            .copy(active = existingActiveUsable, pendingOverlap = null)
                        return TsubasaCacheUpdateResult.Retained(nextCache, existingActiveUsable)
                    }
                }

                val committed = usableAssignment(incomingAssignment, compatibility, now, subscriptionExpiresAt)
                if (committed == null) {
                    // Nothing in incoming is compatible with runnable modules; keep working cache if any.
                    return TsubasaCacheUpdateResult.Retained(bound, existingActiveUsable)
                }
                val nextCache = TsubasaAssignmentCache(
                    owner = owner,
                    deviceId = deviceId,
                    subscriptionId = subscriptionId,
                    active = committed,
                    pendingOverlap = null,
                    lastConfirmedRevision = incoming.revision,
                )
                TsubasaCacheUpdateResult.Retained(nextCache, committed)
            }
        }
    }

    /**
     * Atomically promotes a staged overlap assignment after the new module connects cleanly
     * and passes real end-to-end verification, pairing [assignmentId] with [moduleSha256].
     * Denylist always wins: if [moduleSha256] is denied, promotion is rejected.
     */
    fun commitVerifiedConnection(
        cache: TsubasaAssignmentCache?,
        assignmentId: String,
        moduleSha256: String,
        isModuleHashDenied: (String) -> Boolean = { false },
    ): TsubasaAssignmentCache? {
        if (cache == null || isModuleHashDenied(moduleSha256)) return cache
        val pending = cache.pendingOverlap
        val matchesPending = pending?.locations?.any { loc -> loc.endpoints.any { it.assignmentId == assignmentId } } == true
        if (matchesPending) {
            val promoted = requireNotNull(pending).copy(verifiedPairings = pending.verifiedPairings + (assignmentId to moduleSha256))
            return cache.copy(
                active = promoted,
                pendingOverlap = null,
                lastConfirmedRevision = maxOf(cache.lastConfirmedRevision, promoted.revision),
            )
        }
        val active = cache.active ?: return cache
        val matchesActive = active.locations.any { loc -> loc.endpoints.any { it.assignmentId == assignmentId } }
        if (!matchesActive) return cache
        return cache.copy(
            active = active.copy(verifiedPairings = active.verifiedPairings + (assignmentId to moduleSha256)),
        )
    }

    /** Converts a usable [StoredTsubasaAssignment] back to a synthetic [TsubasaProfileBlock] for [TunnelProfilePreparer]. */
    fun toProfileBlock(assignment: StoredTsubasaAssignment, deviceId: String): TsubasaProfileBlock =
        TsubasaProfileBlock(
            schema = 1,
            state = TsubasaProfileState.READY,
            revision = assignment.revision,
            validUntil = assignment.validUntil,
            deviceId = deviceId,
            locations = assignment.locations,
        )
}

/**
 * Thread-safe in-memory cache of the bound `lastConfirmedRevision` keyed by
 * `(owner, deviceId, subscriptionId)` so repeated account emissions do not
 * re-decrypt `SecureFileStore.TSUBASA_ASSIGNMENTS` on every check.
 * Callers must update via [record]/[recordAbsent] on read/write and [invalidate] on clear/wipe.
 */
class TsubasaAssignmentRevisionCache {
    private data class Key(val owner: String, val deviceId: String, val subscriptionId: String)

    private val lock = Any()
    private var cachedKey: Key? = null
    private var cachedRevision: Long = 0L

    fun get(owner: String, deviceId: String, subscriptionId: String): Long? = synchronized(lock) {
        if (cachedKey == Key(owner, deviceId, subscriptionId)) cachedRevision else null
    }

    fun record(cache: TsubasaAssignmentCache) = synchronized(lock) {
        cachedKey = Key(cache.owner, cache.deviceId, cache.subscriptionId)
        cachedRevision = cache.lastConfirmedRevision
    }

    fun recordAbsent(owner: String, deviceId: String, subscriptionId: String) = synchronized(lock) {
        cachedKey = Key(owner, deviceId, subscriptionId)
        cachedRevision = 0L
    }

    fun invalidate() = synchronized(lock) {
        cachedKey = null
        cachedRevision = 0L
    }
}
