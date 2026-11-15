package com.lumina.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class VncAuthMode {
    /** Prefer macOS ARD (type 30), then VNC password, then none. */
    AUTO,

    /** Classic VNC password (DES challenge-response). */
    VNC_PASSWORD,

    /** macOS Screen Sharing username + password (ARD type 30). */
    MACOS_LOGIN,

    /** No authentication. */
    NONE,
}

@Serializable
data class SshTunnelConfig(
    val host: String,
    val port: Int = 22,
    val username: String,
    val password: String? = null,
    val privateKeyPath: String? = null,
    /** Remote endpoint reached through the tunnel (defaults to the VNC host). */
    val remoteHost: String = "127.0.0.1",
    val remotePort: Int = 5900,
    /**
     * When true, VNC connects direct TCP and SSH is used only for SFTP/files/clipboard.
     * When false, VNC is tunneled through SSH (Screens-style jump host).
     */
    val sidecarOnly: Boolean = false,
    val hostKeyFingerprint: String? = null,
)

/** Saved VNC machine (Screens-style connection card). */
@Serializable
data class VncMachine(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 5900,
    val authMode: VncAuthMode = VncAuthMode.AUTO,
    val username: String? = null,
    val useTls: Boolean = false,
    val sshTunnel: SshTunnelConfig? = null,
    val wakeMacAddress: String? = null,
    val vncTlsFingerprint: String? = null,
) {
    fun toConnectionProfile(): ConnectionProfile = ConnectionProfile(
        id = id,
        name = name,
        hostId = hostEndpointId(),
        preferredTransport = com.lumina.domain.model.TransportType.VNC,
        vncPort = port,
        vncAuthMode = authMode,
        vncUsername = username,
        sshTunnel = sshTunnel,
        useTls = useTls,
        vncTlsFingerprint = vncTlsFingerprint,
        wakeMacAddress = wakeMacAddress,
    )

    fun hostEndpointId(): String = "vnc://${formatMachineEndpoint(host, port)}"
}
