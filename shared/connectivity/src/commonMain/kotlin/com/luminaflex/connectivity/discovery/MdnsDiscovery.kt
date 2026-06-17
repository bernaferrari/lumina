package com.luminaflex.connectivity.discovery

import com.luminaflex.domain.model.Platform

interface MdnsDiscovery {
    suspend fun discover(): List<DiscoveredHost>
    suspend fun advertise(hostId: String, name: String, port: Int)
    suspend fun stopAdvertising()
}

data class DiscoveredHost(
    val id: String,
    val name: String,
    val address: String,
    val port: Int,
    val platform: Platform,
)

class UnsupportedMdnsDiscovery(
    private val platformName: String,
) : MdnsDiscovery {
    private val message =
        "Automatic device discovery is not implemented on $platformName yet. " +
            "Use Find my devices on another platform, manual connect, or relay codes."

    override suspend fun discover(): List<DiscoveredHost> {
        throw UnsupportedOperationException(message)
    }

    override suspend fun advertise(hostId: String, name: String, port: Int) {
        throw UnsupportedOperationException(message)
    }

    override suspend fun stopAdvertising() {
        throw UnsupportedOperationException(message)
    }
}