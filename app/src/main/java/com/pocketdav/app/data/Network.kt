package com.pocketdav.app.data

import java.net.Inet4Address
import java.net.NetworkInterface

object Network {

    /** IPv4 addresses a PC on the same network can reach, best candidates first. */
    fun localAddresses(): List<NetAddress> {
        val result = mutableListOf<Pair<Int, NetAddress>>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull().orEmpty()
        for (ni in interfaces) {
            if (runCatching { !ni.isUp || ni.isLoopback }.getOrDefault(true)) continue
            val name = ni.name.lowercase()
            if (SKIP.any { name.startsWith(it) }) continue
            val (rank, label) = when {
                name.startsWith("wlan") -> 0 to "Wi-Fi"
                name.startsWith("swlan") || name.startsWith("ap") || name.contains("softap") -> 1 to "Hotspot"
                name.startsWith("eth") -> 2 to "Ethernet"
                name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("ncm") -> 3 to "USB tethering"
                else -> 4 to ni.displayName
            }
            ni.inetAddresses.toList().filterIsInstance<Inet4Address>().forEach { addr ->
                addr.hostAddress?.let { result += rank to NetAddress(it, label) }
            }
        }
        return result.sortedBy { it.first }.map { it.second }.distinctBy { it.ip }
    }

    private val SKIP = listOf("rmnet", "ccmni", "dummy", "lo", "p2p", "tun", "ipsec", "v4-")
}
