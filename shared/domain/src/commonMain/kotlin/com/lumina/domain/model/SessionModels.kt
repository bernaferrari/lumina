package com.lumina.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class TransportType {
    QUIC,
    WEBRTC,
    WEBTRANSPORT,

    /** Media over QUIC (moq-rs) — experimental. */
    MOQ,
    VNC,
    RDP,
    GLIFF,
    RELAY,
}

@Serializable
enum class VideoCodec {
    AV1,
    VP9,
    VP8,
    H265,
    H264,
}

@Serializable
enum class AudioCodec {
    OPUS,
    AAC,
}

@Serializable
enum class SessionRole {
    VIEWER,
    HOST,
    COLLABORATOR,
}

@Serializable
enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    NEGOTIATING,
    CONNECTED,
    RECONNECTING,
    ERROR,
}

@Serializable
data class Capability(
    val transport: TransportType = TransportType.QUIC,
    val videoCodec: VideoCodec = VideoCodec.AV1,
    val audioCodec: AudioCodec = AudioCodec.OPUS,
    val bidirectionalAudio: Boolean = true,
    val bidirectionalVideo: Boolean = false,
    val fileTransfer: Boolean = true,
    val clipboardFiles: Boolean = true,
    val collaboration: Boolean = false,
    val recording: Boolean = false,
    val printing: Boolean = false,
    val maxFps: Int = 120,
    val maxResolution: Resolution = Resolution.UHD_4K,
    val targetBitrateKbps: Int = 12_000,
    val colorSpace: ColorSpace = ColorSpace.SRGB,
    val e2ee: Boolean = true,
)

@Serializable
data class Resolution(val width: Int, val height: Int) {
    companion object {
        val HD_1080P = Resolution(1920, 1080)
        val UHD_4K = Resolution(3840, 2160)
        val UHD_5K = Resolution(5120, 2880)
    }
}

@Serializable
data class RemoteDisplay(val index: Int, val width: Int, val height: Int, val name: String, val primary: Boolean = false)

@Serializable
data class NegotiatedSession(
    val sessionId: String,
    val role: SessionRole,
    val hostCapabilities: Capability,
    val clientCapabilities: Capability,
    val agreed: Capability,
    val relayEndpoint: String? = null,
    val relayToken: String? = null,
    val hostAddress: String? = null,
    val certPath: String? = null,
    val hostCertB64: String? = null,
    val connectionPath: ConnectivityPath? = null,
    /** Route selected for the connection; reachability is still unknown until authenticated. */
    val hostPresence: HostPresence = HostPresence.unknown(),
    val iceServers: List<IceServerConfig> = emptyList(),
    val vncAuthMode: VncAuthMode = VncAuthMode.AUTO,
    val vncUsername: String? = null,
    val vncPassword: String? = null,
    val sshTunnel: SshTunnelConfig? = null,
    val useTls: Boolean = false,
    val vncTlsFingerprint: String? = null,
    val rdpUsername: String? = null,
    val rdpPassword: String? = null,
    val rdpDomain: String? = null,
    val rdpTlsFingerprint: String? = null,
    val gliff: GliffProfile? = null,
    val gliffPassword: String? = null,
    /** Endpoint-owned pairing credential proven during the Lumina handshake.
     * Relay routing passwords and support codes are never endpoint authority. */
    val e2eeCredential: String? = null,
    val pairingAuthority: PairingAuthorityKind = PairingAuthorityKind.NATIVE_CERTIFICATE,
    /** Native QUIC routing hints, always verified against this session's pinned host certificate. */
    val hostAddressCandidates: List<String> = emptyList(),
) {
    override fun toString(): String = "NegotiatedSession(sessionId=$sessionId, transport=${agreed.transport}, credentials=<redacted>)"
}

@Serializable
data class ConnectionProfile(
    val id: String,
    val name: String,
    /** Per-computer override; null = use app [com.lumina.domain.model.AppSettings.transportPreference]. */
    val preferredTransportOverride: TransportPreference? = null,
    val hostId: String,
    val preferredTransport: TransportType = TransportType.QUIC,
    val preferredCodec: VideoCodec = VideoCodec.AV1,
    val relayUrl: String? = null,
    /** Relay routing id imported with this computer's pairing; never its identity. */
    val relayDeviceId: String? = null,
    /** Routing authorization for this relay; never an endpoint authentication key. */
    val relayRoutingPassword: String? = null,
    /** Display/connect guidance; the host independently enforces its monotonic deadline. */
    val pairingExpiresAtEpochMs: Long? = null,
    val directP2P: Boolean = true,
    /** Explicit, confirmed browser-screen authority; its endpoint key lives only in the device vault. */
    val browserScreen: BrowserScreenRoute? = null,
    val tailscaleEnabled: Boolean = false,
    val vncPort: Int = 5900,
    val vncAuthMode: VncAuthMode = VncAuthMode.AUTO,
    val vncUsername: String? = null,
    val sshTunnel: SshTunnelConfig? = null,
    val useTls: Boolean = false,
    val vncTlsFingerprint: String? = null,
    val rdpPort: Int = 3389,
    val rdpUsername: String? = null,
    val rdpDomain: String? = null,
    val rdpTlsFingerprint: String? = null,
    val gliff: GliffProfile? = null,
    val wakeMacAddress: String? = null,
) {
    val pairingAuthority: PairingAuthorityKind
        get() = if (browserScreen == null) PairingAuthorityKind.NATIVE_CERTIFICATE else PairingAuthorityKind.BROWSER_SCREEN
}

@Serializable
data class StreamMetrics(
    val latencyMs: Double = 0.0,
    val fps: Double = 0.0,
    val bitrateKbps: Double = 0.0,
    val packetLoss: Double = 0.0,
    val jitterMs: Double = 0.0,
    val deliveredFps: Double = 0.0,
    val decodedFps: Double = 0.0,
    val presentedFps: Double = 0.0,
    val frameAgeMs: Double = 0.0,
    val queueDepth: Int = 0,
    val queueCapacity: Int = 0,
    val backpressureMs: Double = 0.0,
    val backpressureEvents: Long = 0,
    /**
     * Host-originated production statement (NOT a measurement): true only on
     * the idle-but-healthy heartbeat the native host sends when its capture
     * loop deliberately skips encoding an unchanged desktop. Carried on the
     * metrics channel because the session already drains it, but video health
     * must read ONLY this flag — generic metrics never prove the picture is
     * healthy. Defaults false/absent for every measured snapshot and every
     * engine without the signal (VNC/RDP/WebRTC/Sunshine).
     */
    val desktopIdleHealthy: Boolean = false,
    val resolution: Resolution = Resolution.HD_1080P,
)

@Serializable
data class RemoteHost(
    val id: String,
    val displayName: String,
    val platform: Platform,
    val online: Boolean = false,
    val lastSeen: String? = null,
    val capabilities: Capability = Capability(),
    val address: String? = null,
    val port: Int = 4433,
    val path: ConnectivityPath = ConnectivityPath.MDNS,
    /** Typed presence; [online] remains as a compatibility projection for older UI callers. */
    val presence: HostPresence = HostPresence.unknown(routeKind = path.toHostRouteKind()),
)

@Serializable
enum class Platform {
    ANDROID,
    IOS,
    WINDOWS,
    MACOS,
    LINUX,
    WEB,
}
