package com.lumina.engine.platform

import com.lumina.engine.rust.IosPlatformRustBridge

actual object PlatformRust {
    actual fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = IosPlatformRustBridge.mdnsDiscoverHosts(timeoutMs)

    actual fun vncDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = IosPlatformRustBridge.vncDiscoverHosts(timeoutMs)

    actual fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String) {
        IosPlatformRustBridge.mdnsAdvertise(hostId, name, port, platform)
    }

    actual fun mdnsStopAdvertising() {
        IosPlatformRustBridge.mdnsStopAdvertising()
    }

    internal actual fun openVncSession(options: VncConnectOptions): OwnedVncSession = IosPlatformRustBridge.openVncSession(options)

    internal actual suspend fun openRdpSession(options: RdpConnectOptions): OwnedRdpSession = IosPlatformRustBridge.openRdpSession(options)
}
