package com.luminaflex.connectivity

import com.luminaflex.domain.model.RemoteHost
import kotlinx.coroutines.flow.Flow

interface ConnectivityManager {
    fun observeConnectionState(): Flow<ConnectionState>

    suspend fun discoverHosts(forceLocalDiscovery: Boolean = false, localOnly: Boolean = false): List<RemoteHost>

    suspend fun connectP2P(hostId: String): P2PSession

    suspend fun connectViaRelay(hostId: String, relayUrl: String): RelaySession

    suspend fun enableTailscale(): Result<Unit>

    suspend fun enableWireGuard(config: String): Result<Unit>
}

data class ConnectionState(
    val mode: ConnectionMode = ConnectionMode.IDLE,
    val endpoint: String? = null,
    val latencyMs: Double = 0.0,
    val encrypted: Boolean = true,
)

enum class ConnectionMode {
    IDLE,
    MDNS_DISCOVERY,
    DIRECT_P2P,
    RELAY,
    TAILSCALE,
    WIREGUARD,
}

data class P2PSession(val sessionId: String, val localEndpoint: String, val remoteEndpoint: String, val quicPort: Int = 4433)

data class RelaySession(val sessionId: String, val relayUrl: String, val token: String)
