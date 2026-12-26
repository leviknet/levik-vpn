package com.leviknet.vpn.vpn

import com.leviknet.vpn.R
import com.leviknet.vpn.core.network.WhitelistMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class VpnConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    PAUSED,
    STOPPING,
    ERROR,

    /** Kill Switch engaged: TUN captures all traffic and drops it until restored. */
    LOCKDOWN,
}

enum class VpnFailure {
    CORE_UNAVAILABLE,
    INVALID_PROFILE,
    PERMISSION_REVOKED,
    NETWORK,
    NETWORK_REQUIREMENT,
}

enum class HotSwitchPhase { PREPARING, APPLIED, FAILED, UNCERTAIN }

/** Separate from the lifecycle: the power button must still be able to stop a running core. */
enum class InternetCheck { UNKNOWN, CHECKING, VERIFIED, BLOCKED, OFFLINE }

enum class RepairState { TESTING, RESTORED, FAILED, NO_ALTERNATIVE, UNCONFIRMED, CANCELLED, SAVED }

internal val InternetCheck.title: Int? get() = when (this) {
    InternetCheck.CHECKING -> R.string.internet_checking
    InternetCheck.UNKNOWN -> R.string.internet_unknown
    InternetCheck.VERIFIED -> null
    InternetCheck.BLOCKED -> R.string.internet_blocked
    InternetCheck.OFFLINE -> R.string.internet_offline
}

data class HotSwitchSnapshot(
    val phase: HotSwitchPhase,
    val targetServerId: String,
    val targetServerName: String? = null,
    val preferenceSaved: Boolean = true,
)

data class VpnSnapshot(
    val state: VpnConnectionState = VpnConnectionState.DISCONNECTED,
    val engine: TunnelEngineKind? = null,
    val subscriptionId: String? = null,
    val serverId: String? = null,
    val serverName: String? = null,
    val serverCountryCode: String? = null,
    val effectiveRoutingProfile: EffectiveRoutingProfile = EffectiveRoutingProfile.USER_SELECTED,
    val whitelistMode: WhitelistMode = WhitelistMode.UNKNOWN,
    val downloadedBytes: Long = 0,
    val uploadedBytes: Long = 0,
    val downloadBytesPerSecond: Long = 0,
    val uploadBytesPerSecond: Long = 0,
    val connectedDurationSeconds: Long = 0,
    val pausedRemainingSeconds: Long = 0,
    /** The pause is Levik Home's: the name of the home whose router protects the network. */
    val pausedAtHome: String? = null,
    val failure: VpnFailure? = null,
    val failureDetail: String? = null,
    val externalPoolProgress: ExternalPoolProgress? = null,
    /** The main route is acknowledged separately from the live VPN interface. */
    val mainSelectionCertain: Boolean = true,
    val hotSwitch: HotSwitchSnapshot? = null,
    val hotSwitchServerIds: Set<String> = emptySet(),
    /** The server the user chose sends but carries no traffic on this network: likely blocked by the operator. */
    val trafficBlockedServerId: String? = null,
    val internetCheck: InternetCheck = InternetCheck.UNKNOWN,
    val repair: RepairState? = null,
    internal val serviceRouteFingerprint: String? = null,
    internal val ownerGeneration: Long = 0,
    /** Changes on reconnect, manual selection or repair, even if the same server is retained. */
    internal val routeRevision: Long = 0,
    internal val ownerActive: Boolean = false,
)

internal fun VpnSnapshot.permitsMeasuredSwitch(owner: Long, revision: Long): Boolean =
    ownerActive && ownerGeneration == owner && routeRevision == revision &&
        state == VpnConnectionState.CONNECTED && serverId != null && subscriptionId != null &&
        mainSelectionCertain && hotSwitch?.phase != HotSwitchPhase.PREPARING && repair != RepairState.TESTING

internal fun VpnSnapshot.nextRouteRevision(next: VpnSnapshot): Long {
    val routeChanged = state != next.state || serverId != next.serverId || subscriptionId != next.subscriptionId ||
        (next.repair == RepairState.TESTING && repair != next.repair) ||
        (next.hotSwitch?.phase == HotSwitchPhase.PREPARING && hotSwitch != next.hotSwitch)
    return if (routeChanged) routeRevision + 1 else routeRevision
}

internal fun VpnSnapshot.connectionCheck(): InternetCheck? = when {
    state != VpnConnectionState.CONNECTED || engine == TunnelEngineKind.LEVIK_GAME -> null
    !mainSelectionCertain -> InternetCheck.UNKNOWN
    repair == RepairState.TESTING -> InternetCheck.CHECKING
    hotSwitch?.phase == HotSwitchPhase.PREPARING -> InternetCheck.CHECKING
    trafficBlockedServerId != null && trafficBlockedServerId == serverId -> InternetCheck.BLOCKED
    else -> internetCheck
}

internal fun VpnSnapshot.checked(check: InternetCheck): VpnSnapshot = copy(
    internetCheck = check,
    trafficBlockedServerId = serverId.takeIf { check == InternetCheck.BLOCKED },
)

/** Smart Auto has already downloaded data through this exit. Publish that proof only after
 * the live core acknowledges the same target, never on a rollback or an uncertain write. */
internal fun VpnSnapshot.verifiedAutomaticSwitch(targetId: String, saved: Boolean): VpnSnapshot {
    val pending = hotSwitch ?: return this
    if (state != VpnConnectionState.CONNECTED || !mainSelectionCertain || serverId != targetId ||
        pending.phase != HotSwitchPhase.PREPARING || pending.targetServerId != targetId ||
        repair == RepairState.TESTING
    ) return this
    return copy(hotSwitch = if (saved) null else pending.copy(phase = HotSwitchPhase.APPLIED, preferenceSaved = false))
        .checked(InternetCheck.VERIFIED)
}

object VpnStateStore {
    private val mutableState = MutableStateFlow(VpnSnapshot())
    val state: StateFlow<VpnSnapshot> = mutableState.asStateFlow()

    internal fun claim(owner: Long) {
        mutableState.update { current ->
            if (owner > current.ownerGeneration) {
                VpnSnapshot(
                    ownerGeneration = owner,
                    ownerActive = true,
                )
            } else {
                current
            }
        }
    }

    /** Invalidate queued observations before an asynchronous core transition starts. */
    internal fun invalidateMeasurements(owner: Long) {
        mutableState.update { current ->
            if (current.ownerGeneration == owner && current.ownerActive)
                current.copy(routeRevision = current.routeRevision + 1) else current
        }
    }

    internal fun update(owner: Long, transform: (VpnSnapshot) -> VpnSnapshot) {
        mutableState.update { current ->
            if (current.ownerGeneration == owner && current.ownerActive) {
                val next = transform(current)
                next.copy(
                    ownerGeneration = owner,
                    routeRevision = current.nextRouteRevision(next),
                    ownerActive = true,
                )
            } else {
                current
            }
        }
    }

    internal fun set(owner: Long, snapshot: VpnSnapshot) {
        update(owner) { snapshot }
    }

    internal fun release(owner: Long, preserveTerminalError: Boolean) {
        mutableState.update { current ->
            if (current.ownerGeneration != owner || !current.ownerActive) {
                current
            } else if (preserveTerminalError && current.state == VpnConnectionState.ERROR) {
                current.copy(ownerActive = false)
            } else {
                VpnSnapshot(
                    ownerGeneration = owner,
                    ownerActive = false,
                )
            }
        }
    }
}
