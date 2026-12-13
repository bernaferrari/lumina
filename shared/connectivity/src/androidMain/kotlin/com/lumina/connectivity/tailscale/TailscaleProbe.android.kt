package com.lumina.connectivity.tailscale

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton
import java.net.NetworkInterface
import java.net.SocketException

@Singleton
actual class TailscaleProbe actual constructor() {
    actual suspend fun status(): TailscaleStatus = withContext(Dispatchers.IO) {
        androidTailscaleStatus {
            NetworkInterface.getNetworkInterfaces()?.asSequence()
                ?.filter { it.isUp }
                ?.map { iface ->
                    ActiveInterface(iface.name, iface.inetAddresses.asSequence().mapNotNull { it.hostAddress }.toList())
                }
        }
    }

    // A VPN interface can disappear during a network switch. Let the session
    // dial explicit peer addresses and use Android's resolver for MagicDNS.
    actual suspend fun resolvePeer(hostId: String): String? =
        hostId.takeIf { isTailscaleAddress(it) || isTailscaleDnsName(it) }
}

internal data class ActiveInterface(val name: String, val addresses: List<String>)

// Interface enumeration and isUp can both fail during a handover. A failed
// snapshot means the status is unknown, not that the VPN has stopped.
internal fun androidTailscaleStatus(readInterfaces: () -> Sequence<ActiveInterface>?): TailscaleStatus = try {
    val interfaces = readInterfaces().orEmpty().toList()
    val localIp = chooseTailscaleAddress(interfaces.flatMap { it.addresses })
    TailscaleStatus(
        available = localIp != null || interfaces.any { it.name.contains("tailscale", ignoreCase = true) },
        localIp = localIp,
    )
} catch (_: SocketException) {
    TailscaleStatus(available = false)
} catch (_: SecurityException) {
    TailscaleStatus(available = false)
}
