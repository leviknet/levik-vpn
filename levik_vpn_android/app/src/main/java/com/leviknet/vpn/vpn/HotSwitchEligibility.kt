package com.leviknet.vpn.vpn

import java.time.Instant

/** A refreshed envelope can authorize the same routes already loaded by the core. */
internal fun canReuseInstalledHotSwitchProfile(
    installed: PreparedTunnelProfile,
    latest: PreparedTunnelProfile,
    now: Instant = Instant.now(),
): Boolean = latest.subscriptionId == installed.subscriptionId && latest.version == installed.version &&
    !latest.gameOnly && !installed.gameOnly && latest.directCidrs == installed.directCidrs &&
    latest.directDomains == installed.directDomains && latest.proxyDomains == installed.proxyDomains &&
    latest.directApps == installed.directApps &&
    latest.subscriptionExpiresAt?.let { value -> runCatching { Instant.parse(value).isAfter(now) }.getOrDefault(false) } != false

/** Only the exact ordinary configuration installed in this live core can be reused. */
internal fun hotSwitchEligibleServers(
    installed: List<TunnelServer>,
    installedProfile: PreparedTunnelProfile,
    latestProfile: PreparedTunnelProfile?,
    now: Instant = Instant.now(),
): List<TunnelServer> {
    val latest = latestProfile ?: return emptyList()
    if (!canReuseInstalledHotSwitchProfile(installedProfile, latest, now)) return emptyList()
    return installed.filter { source ->
        source.engine == TunnelEngineKind.XRAY && source.isSmartAutoCandidate() &&
            latest.servers.firstOrNull { it.id == source.id } == source
    }
}

/** A force reconnect must not tear down a live VPN for a removed target and
 * then silently connect to the first server in a refreshed profile. */
internal fun hotSwitchReconnectTargetExists(
    profile: PreparedTunnelProfile?, subscriptionId: String?, serverId: String?, now: Instant = Instant.now(),
): Boolean = profile != null && subscriptionId != null && profile.subscriptionId == subscriptionId &&
    profile.servers.any { it.id == serverId } && profile.subscriptionExpiresAt?.let { value ->
        runCatching { Instant.parse(value).isAfter(now) }.getOrDefault(false)
    } != false
