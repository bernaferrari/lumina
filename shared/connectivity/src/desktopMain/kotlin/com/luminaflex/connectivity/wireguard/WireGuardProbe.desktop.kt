package com.luminaflex.connectivity.wireguard

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton
import java.net.NetworkInterface

@Singleton
actual class WireGuardProbe actual constructor() {
    actual suspend fun status(): WireGuardStatus = withContext(Dispatchers.IO) {
        val iface = findWireGuardInterface()
        WireGuardStatus(
            available = iface != null,
            interfaceName = iface?.name,
            localIp =
            iface
                ?.inetAddresses
                ?.toList()
                ?.mapNotNull { it.hostAddress }
                ?.firstOrNull { !it.contains(':') },
        )
    }

    actual suspend fun resolvePeer(hostId: String, config: String?): String? = withContext(Dispatchers.IO) {
        if (!status().available) return@withContext null
        config
            ?.lineSequence()
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("Endpoint", ignoreCase = true) && it.contains(hostId, ignoreCase = true) }
            ?.substringAfter('=')
            ?.trim()
            ?.substringBefore(':')
    }

    private fun findWireGuardInterface(): NetworkInterface? = NetworkInterface.getNetworkInterfaces().toList().firstOrNull { iface ->
        iface.isUp &&
            (
                iface.name.startsWith("wg") ||
                    iface.name.startsWith("utun") ||
                    iface.displayName?.contains("wireguard", true) == true
                )
    }
}
