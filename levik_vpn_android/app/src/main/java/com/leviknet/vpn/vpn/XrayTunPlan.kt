package com.leviknet.vpn.vpn

// The regular Xray configuration blocks IPv6. Let Android reject that family
// before apps try to use it through a TUN that cannot forward it.
internal fun xrayTunPlan(primaryDns: String, secondaryDns: String, ipv6Enabled: Boolean = false) = TunPlan(
    mtu = XrayConfigBuilder.TUN_MTU,
    addresses = buildList {
        add(TunAddress("172.30.0.2", 30))
        if (ipv6Enabled) add(TunAddress("2600:1900:4000:5255::2", 64))
    },
    dnsServers = listOf(primaryDns, secondaryDns).distinct(),
    ipv6Enabled = ipv6Enabled,
)
