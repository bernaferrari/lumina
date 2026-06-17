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