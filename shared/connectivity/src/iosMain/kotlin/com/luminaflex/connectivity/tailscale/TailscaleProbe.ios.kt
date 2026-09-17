package com.luminaflex.connectivity.tailscale

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton

@Singleton
actual class TailscaleProbe actual constructor() {
    actual suspend fun status(): TailscaleStatus = withContext(Dispatchers.Default) {
        // The Network Extension does not expose a trustworthy local status API here.
        // An explicit Tailscale address may still be used by the caller.
        TailscaleStatus(available = false, localIp = null, peers = emptyList())
    }

    actual suspend fun resolvePeer(hostId: String): String? = withContext(Dispatchers.Default) {
        if (isTailscaleAddress(hostId) || isTailscaleDnsName(hostId)) hostId else null
    }
}
