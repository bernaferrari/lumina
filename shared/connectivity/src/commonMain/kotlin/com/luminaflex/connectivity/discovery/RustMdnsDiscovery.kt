package com.luminaflex.connectivity.discovery

import com.luminaflex.domain.model.Platform
import com.luminaflex.engine.platform.PlatformRust
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Rust [lumina-discovery] backend — same code path on Android, iOS, and desktop. */
class RustMdnsDiscovery : MdnsDiscovery {
    override suspend fun discover(): List<DiscoveredHost> = withContext(Dispatchers.Default) {
        PlatformRust.mdnsDiscoverHosts(timeoutMs = 2_500).map { host ->
            DiscoveredHost(
                id = host.id,
                name = host.name,
                address = host.address,
                port = host.port,
                platform =
                runCatching { Platform.valueOf(host.platform.uppercase()) }
                    .getOrDefault(Platform.LINUX),
            )
        }
    }

    override suspend fun advertise(hostId: String, name: String, port: Int) = withContext(Dispatchers.Default) {
        PlatformRust.mdnsAdvertise(
            hostId = hostId,
            name = name,
            port = port,
            platform = currentPlatformName(),
        )
    }

    override suspend fun stopAdvertising() = withContext(Dispatchers.Default) {
        PlatformRust.mdnsStopAdvertising()
    }
}

internal expect fun currentPlatformName(): String
