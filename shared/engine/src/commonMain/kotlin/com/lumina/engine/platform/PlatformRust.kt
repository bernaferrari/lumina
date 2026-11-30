package com.lumina.engine.platform

data class RustDiscoveredHost(val id: String, val name: String, val address: String, val port: Int, val platform: String)

/** UniFFI-backed platform services shared by Android, iOS, and desktop. */
expect object PlatformRust {
    fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost>

    fun vncDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost>

    fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String)

    fun mdnsStopAdvertising()

    internal fun openVncSession(options: VncConnectOptions): OwnedVncSession

    internal suspend fun openRdpSession(options: RdpConnectOptions): OwnedRdpSession
}
