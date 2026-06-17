package com.luminaflex.connectivity.tailscale

import org.koin.core.annotation.Singleton

data class TailscalePeer(
    val id: String,
    val hostName: String,
    val dnsName: String?,
    val tailscaleIp: String,
    val online: Boolean,
)

data class TailscaleStatus(
    val available: Boolean,
    val localIp: String? = null,
    val peers: List<TailscalePeer> = emptyList(),
)

@Singleton
expect class TailscaleProbe() {
    suspend fun status(): TailscaleStatus
    suspend fun resolvePeer(hostId: String): String?
}