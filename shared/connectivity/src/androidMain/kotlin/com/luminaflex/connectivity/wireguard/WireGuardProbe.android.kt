package com.luminaflex.connectivity.wireguard

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton
import java.net.NetworkInterface

@Singleton
actual class WireGuardProbe actual constructor() {
    actual suspend fun status(): WireGuardStatus = withContext(Dispatchers.IO) {
        val iface =
            NetworkInterface.getNetworkInterfaces().toList().firstOrNull { iface ->
                iface.isUp && (iface.name.startsWith("wg") || iface.name.contains("tun", ignoreCase = true))
            }
        WireGuardStatus(
            available = iface != null,
            interfaceName = iface?.name,
            localIp =
            iface
                ?.inetAddresses
                ?.toList()
                ?.mapNotNull { it.hostAddress?.substringBefore('%') }
                ?.firstOrNull { !it.contains(':') },
        )
    }

    actual suspend fun resolvePeer(hostId: String, config: String?): String? = null
}
