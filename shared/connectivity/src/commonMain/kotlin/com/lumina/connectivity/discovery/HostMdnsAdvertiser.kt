package com.lumina.connectivity.discovery

import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.repository.ConfigRepository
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
        suspendRunCatching { mdns.advertise(hostId = hostId, name = name, port = port) }
    }

    suspend fun stop() {
        suspendRunCatching { mdns.stopAdvertising() }
    }
}
