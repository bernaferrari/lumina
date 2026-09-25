package com.lumina.connectivity.discovery

import com.lumina.domain.model.Platform
import com.lumina.engine.platform.PlatformRust
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Rust [lumina-discovery] backend — same code path on Android, iOS, and desktop. */
class RustVncDiscovery : VncDiscovery {
    override suspend fun discover(): List<DiscoveredHost> = withContext(Dispatchers.Default) {
        PlatformRust.vncDiscoverHosts(timeoutMs = 2_500).map { host ->
            DiscoveredHost(
                id = host.id,
                name = host.name,
                address = host.address,
                port = host.port,
                // Unknown platform strings stay macOS, the VNC scan's default
                // since the backend was introduced.
                platform =
                runCatching { Platform.valueOf(host.platform.uppercase()) }
                    .getOrDefault(Platform.MACOS),
            )
        }
    }
}
