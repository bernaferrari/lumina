package com.luminaflex.connectivity.tailscale

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton
import java.net.NetworkInterface

@Singleton
actual class TailscaleProbe actual constructor() {

    actual suspend fun status(): TailscaleStatus = withContext(Dispatchers.IO) {
        val localIp = findTailscaleIpv4()
        TailscaleStatus(
            available = localIp != null || detectTailscaleInterface(),
            localIp = localIp,
        )
    }

    actual suspend fun resolvePeer(hostId: String): String? = withContext(Dispatchers.IO) {
        if (!status().available) return@withContext null
        if (isTailscaleIp(hostId)) return@withContext hostId
        null
    }

    private fun detectTailscaleInterface(): Boolean =
        NetworkInterface.getNetworkInterfaces().toList().any { iface ->
            iface.isUp && (iface.name.contains("tun", ignoreCase = true) || iface.name.contains("tailscale", true))
        }

    private fun findTailscaleIpv4(): String? =
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .firstOrNull { isTailscaleIp(it) }

    private fun isTailscaleIp(value: String): Boolean {
        val octets = value.split('.')
        if (octets.size != 4) return false
        return octets[0].toIntOrNull() == 100
    }
}