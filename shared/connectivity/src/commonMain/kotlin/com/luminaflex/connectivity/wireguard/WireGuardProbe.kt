package com.luminaflex.connectivity.wireguard

import org.koin.core.annotation.Singleton

data class WireGuardStatus(
    val available: Boolean,
    val interfaceName: String? = null,
    val localIp: String? = null,
)

@Singleton
expect class WireGuardProbe() {
    suspend fun status(): WireGuardStatus
    suspend fun resolvePeer(hostId: String, config: String?): String?
}