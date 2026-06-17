package com.luminaflex.connectivity.wireguard

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton

@Singleton
actual class WireGuardProbe actual constructor() {

    actual suspend fun status(): WireGuardStatus = withContext(Dispatchers.Default) {
        WireGuardStatus(available = false)
    }

    actual suspend fun resolvePeer(hostId: String, config: String?): String? = null
}