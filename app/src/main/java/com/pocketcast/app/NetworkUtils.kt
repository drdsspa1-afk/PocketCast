package com.pocketcast.app

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    /**
     * Returns the device's current Wi-Fi or Hotspot IPv4 address.
     * Prioritizes wlan / ap / swlan interfaces over cellular (rmnet/ccmni).
     */
    fun getLocalIpv4Address(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val preferred = mutableListOf<String>()
            val fallback = mutableListOf<String>()

            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val name = intf.name.lowercase()
                for (addr in intf.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) {
                            preferred.add(ip)
                        } else if (!name.startsWith("rmnet") && !name.startsWith("ccmni")) {
                            fallback.add(ip)
                        }
                    }
                }
            }
            preferred.firstOrNull() ?: fallback.firstOrNull() ?: "127.0.0.1"
        } catch (e: Exception) {
            "127.0.0.1"
        }
    }
}
