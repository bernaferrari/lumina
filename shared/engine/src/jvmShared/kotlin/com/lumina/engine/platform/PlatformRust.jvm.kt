package com.lumina.engine.platform

import com.lumina.engine.rust.UniffiBridgeCore

actual object PlatformRust {
    actual fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = UniffiBridgeCore.mdnsDiscoverHosts(timeoutMs)

    actual fun vncDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> = UniffiBridgeCore.vncDiscoverHosts(timeoutMs)

    actual fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String) {
        UniffiBridgeCore.mdnsAdvertise(hostId, name, port, platform)
    }

    actual fun mdnsStopAdvertising() {
        UniffiBridgeCore.mdnsStopAdvertising()
    }

    internal actual fun openVncSession(options: VncConnectOptions): OwnedVncSession = UniffiBridgeCore.openVncSession(vncConfig(options))

    internal actual suspend fun openRdpSession(options: RdpConnectOptions): OwnedRdpSession = UniffiBridgeCore.openRdpSession(
        uniffi.lumina_ffi.LuminaRdpConnectConfig(
            host = options.host,
            port = options.port.toUShort(),
            username = options.username,
            password = options.password,
            domain = options.domain,
            width = options.width.toUShort(),
            height = options.height.toUShort(),
            pinnedFingerprint = options.pinnedFingerprint,
        ),
    )

    private fun vncConfig(options: VncConnectOptions) = uniffi.lumina_ffi.LuminaVncConnectConfig(
        endpoint = options.endpoint,
        password = options.password,
        username = options.username,
        authMode = options.authMode,
        ssh = options.sshTunnel?.let { ssh ->
            uniffi.lumina_ffi.LuminaVncSshConfig(
                host = ssh.host,
                port = ssh.port.toUShort(),
                username = ssh.username,
                password = ssh.password,
                privateKeyPath = ssh.privateKeyPath,
                hostKeyFingerprint = ssh.hostKeyFingerprint,
                remoteHost = ssh.remoteHost,
                remotePort = ssh.remotePort.toUShort().takeIf { ssh.remotePort > 0 },
            )
        },
        useTls = options.useTls,
        pinnedFingerprint = options.pinnedFingerprint,
    )
}
