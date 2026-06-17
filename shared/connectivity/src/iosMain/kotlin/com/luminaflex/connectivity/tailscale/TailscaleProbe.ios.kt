package com.luminaflex.connectivity.tailscale

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton

@Singleton
actual class TailscaleProbe actual constructor() {

    actual suspend fun status(): TailscaleStatus = withContext(Dispatchers.Default) {
        TailscaleStatus(available = false)
    }

    actual suspend fun resolvePeer(hostId: String): String? = withContext(Dispatchers.Default) {
        if (isTailscaleIp(hostId)) hostId else null
    }

    private fun isTailscaleIp(value: String): Boolean {
        val octets = value.split('.')
        if (octets.size != 4) return false
        return octets[0].toIntOrNull() == 100
    }
}