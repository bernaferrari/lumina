package com.luminaflex.connectivity.discovery

import com.luminaflex.domain.repository.ConfigRepository
import org.koin.core.annotation.Singleton

/** Advertises this device on the LAN while host mode is active. */
@Singleton
class HostMdnsAdvertiser(private val mdns: MdnsDiscovery, private val configRepository: ConfigRepository) {
    suspend fun start(port: Int = 4433) {
        val config = configRepository.getConfig()
        if (!config.connectivity.mdnsDiscovery) return

        val hostId =
            config.connectivity.relayDeviceId?.takeIf { it.isNotBlank() }
                ?: "lumina-${currentPlatformName().lowercase()}"
        val name =
            config.connectivity.relayDeviceName?.takeIf { it.isNotBlank() }
                ?: "Lumina device"
        runCatching { mdns.advertise(hostId = hostId, name = name, port = port) }
    }

    suspend fun stop() {
        runCatching { mdns.stopAdvertising() }
    }
}
