package com.nuvio.app.features.cast

import java.net.Inet4Address
import java.net.NetworkInterface

/** The phone's own Wi-Fi / Ethernet side of the local network, which the TV is on. */
internal object LanNetwork {
    /** The LAN interface, never a VPN tunnel or mobile data. */
    fun lanInterface(): NetworkInterface? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { nif ->
                nif.isUp && !nif.isLoopback && !nif.isVirtual && !isTunnel(nif.name) &&
                    nif.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress }
            }
            // Wi-Fi first, then Ethernet, then anything else private.
            .sortedBy { nif ->
                when {
                    nif.name.startsWith("wlan") -> 0
                    nif.name.startsWith("eth") -> 1
                    else -> 2
                }
            }
            .firstOrNull()
    }.getOrNull()

    /** The phone's IPv4 address on the LAN, e.g. 192.168.1.23. */
    fun lanIpv4(): String? = lanInterface()?.inetAddresses?.toList()
        ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        ?.hostAddress

    private fun isTunnel(name: String): Boolean =
        name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet") ||
            name.startsWith("ccmni") || name.startsWith("ipsec") || name.startsWith("wg")
}
