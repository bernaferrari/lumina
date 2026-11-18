package com.lumina.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class LuminaConfig(
    val version: Int = 2,
    val app: AppSettings = AppSettings(),
    val streaming: StreamingSettings = StreamingSettings(),
    val connectivity: ConnectivitySettings = ConnectivitySettings(),
    val security: SecuritySettings = SecuritySettings(),
    val features: FeatureFlags = FeatureFlags(),
    val plugins: PluginSettings = PluginSettings(),
    val viewer: ViewerSettings = ViewerSettings(),
)

@Serializable
data class AppSettings(
    val theme: String = "system",
    /** Material color source: dynamic follows Android wallpaper; named values use a Lumina palette. */
    val accent: String = "omarchy",
    /** During a session with an Omarchy computer, take on that computer's theme. */
    val matchHostTheme: Boolean = true,
    /** Reduce interface motion even when the platform has no accessible system preference. */
    val reduceMotion: Boolean = false,
    val toolbarLayout: String = "default",
    val savedLayouts: Map<String, String> = emptyMap(),
    /** Android: promoted ongoing / live-update style host notification. */
    val hostLiveNotification: Boolean = true,
    /**
     * Consent for host-notification banner popups during a session. Off by default:
     * the quiet indicator and its inbox are shown either way.
     */
    val notificationBanners: Boolean = false,
    /** Reconnect to [ViewerSettings.lastConnectedHostId] when the app opens. */
    val autoConnectEnabled: Boolean = false,
    /** When true, session screen retries once after a transient disconnect. */
    val autoReconnectSessions: Boolean = true,
    /**
     * Desktop: show host controls in the menu bar / system tray.
     * When off, the icon still appears while screen sharing is active (like Chrome Remote Desktop).
     */
    val menuBarIconEnabled: Boolean = true,
    val hideDockWhenBackgrounded: Boolean = false,
    /** Session wire protocol preference (see [TransportPreference]). */
    val transportPreference: TransportPreference = TransportPreference.AUTO,
    /** True after the first-run onboarding wizard completed or was skipped. */
    val onboardingCompleted: Boolean = false,
)

@Serializable
data class ViewerSettings(
    /** Ordered favorites, scoped to the paired computer identity. */
    val companionFavorites: Map<String, List<CompanionFavorite>> = emptyMap(),
    /** Validated companion deck layout ids, scoped to the paired computer identity. */
    val companionDeckLayouts: Map<String, String> = emptyMap(),
    /** Per-computer opt-in to read host-notification CONTENT (N06); count and availability stay either way. */
    val notificationContentHosts: Set<String> = emptySet(),
    val hostAddress: String = "127.0.0.1:4433",
    val hostCertPath: String = "config/host-cert.der",
    /** Last selected phone/tablet viewport preset id for session viewer. */
    val lastViewportPresetId: String = ViewportPreset.Full.id,
    /** Pointer mapping: [RemotePointerMode.id], or empty for this device's default. */
    val lastPointerMode: String = "",
    /** Most recently opened remote host (used for auto-connect). */
    val lastConnectedHostId: String? = null,
    val lastConnectedHostName: String? = null,
    /** When each computer last connected (epoch ms), for Home's details and recent list. */
    val lastConnectedAt: Map<String, Long> = emptyMap(),
    /** Password for the pending relay device connection (9-digit ID flow). */
    val relayConnectPassword: String? = null,
    val relayConnectDeviceId: String? = null,
    val relayConnectUrl: String? = null,
    /**
     * Bilinear upscaling when the stream is scaled to fit the viewer window.
     * Off uses nearest-neighbor for a crisp, pixel-aligned look.
     */
    val smoothScaling: Boolean = true,
    /** The one-time tip about picking windows up on a touch screen has been seen. */
    val liftHintSeen: Boolean = false,
)

@Serializable
enum class FrameRateOption(val fps: Int, val label: String) {
    FPS_30(30, "30"),
    FPS_60(60, "60"),
    FPS_120(120, "120"),
    ;

    companion object {
        fun fromFps(fps: Int): FrameRateOption = entries.find { it.fps == fps } ?: FPS_60
    }
}

@Serializable
enum class CodecPreference {
    /** Let the host and viewer negotiate the best mutually-supported codec. */
    AUTO,
    H265,
    H264,
    AV1,
    VP9,
    ;

    /** Concrete [VideoCodec] to prefer, or null for automatic selection. */
    fun toVideoCodec(): VideoCodec? = when (this) {
        AUTO -> null
        H265 -> VideoCodec.H265
        H264 -> VideoCodec.H264
        AV1 -> VideoCodec.AV1
        VP9 -> VideoCodec.VP9
    }
}

/** Hard ceiling on stream resolution; NATIVE leaves it uncapped. */
@Serializable
enum class ResolutionCap(val label: String, val width: Int, val height: Int) {
    NATIVE("Native", width = 0, height = 0),
    FHD_1080P("1080p", width = 1920, height = 1080),
    HD_720P("720p", width = 1280, height = 720),
    SD_540P("540p", width = 960, height = 540),
}

/** Hard ceiling on stream frame rate, independent of the adaptive target fps. */
@Serializable
enum class FrameRateCap(val fps: Int, val label: String) {
    FPS_120(120, "120fps"),
    FPS_60(60, "60fps"),
    FPS_30(30, "30fps"),
    FPS_15(15, "15fps"),
}

@Serializable
data class StreamingSettings(
    val targetFps: Int = 60,
    /** When true, FPS stays at [targetFps]; adaptive quality only tunes resolution/bitrate. */
    val frameRateLock: Boolean = true,
    val targetBitrateKbps: Int = 12_000,
    val qualityPreset: StreamQualityPreset = StreamQualityPreset.AUTO,
    val wideColorEnabled: Boolean = false,
    val adaptiveQuality: Boolean = true,
    val preferredCodec: VideoCodec = VideoCodec.AV1,
    val gpuAcceleration: Boolean = true,
    val regionOfInterest: Boolean = true,
    /** User-facing codec preference; AUTO lets negotiation pick the best mutually-supported codec. */
    val codecPreference: CodecPreference = CodecPreference.AUTO,
    /** Hard ceiling on stream resolution; NATIVE leaves it uncapped. */
    val resolutionCap: ResolutionCap = ResolutionCap.NATIVE,
    /** Hard ceiling on stream frame rate, independent of [targetFps]/[frameRateLock]. */
    val frameRateCap: FrameRateCap = FrameRateCap.FPS_60,
    /** User preference only; FEC is not applied on the Lumina wire yet. */
    val forwardErrorCorrection: Boolean = false,
)

@Serializable
data class ConnectivitySettings(
    val relayUrl: String? = null,
    val selfHostRelay: Boolean = false,
    val relayDeviceId: String? = null,
    val relayDevicePassword: String? = null,
    val relayDeviceToken: String? = null,
    /** Self-hosted relay enrollment credential. Never included in a viewer invitation. */
    val relayEnrollmentToken: String? = null,
    val relayDeviceName: String? = null,
    /** Host: ask relay to show this device in everyone's “My computers” list. */
    val pinMyComputerOnRelay: Boolean = true,
    val directP2P: Boolean = true,
    val mdnsDiscovery: Boolean = true,
    val tailscaleEnabled: Boolean = false,
    val wireguardEnabled: Boolean = false,
    val preconnectHosts: List<String> = emptyList(),
    val defaultQuicPort: Int = 4433,
    val defaultVncPort: Int = 5900,
    val preferTailscaleOverLan: Boolean = true,
    val relayFallback: Boolean = true,
    val stunUrls: List<String> = listOf("stun:stun.l.google.com:19302"),
    val turnUrl: String? = null,
    val turnUsername: String? = null,
    val turnCredential: String? = null,
    /**
     * Full ICE server list from the last successful relay bootstrap (STUN + all
     * TURN transports). Preferred by [iceServersFromConfig] over the single
     * [turnUrl] fields so TCP/TLS fallbacks survive app restart.
     */
    val iceServers: List<IceServerConfig> = emptyList(),
    val relayAuthorityRevision: Long = 0,
)

@Serializable
data class SecuritySettings(
    val e2ee: Boolean = true,
    val requirePin: Boolean = false,
    /** SHA-style hash from [com.lumina.domain.security.PinHasher]; never store raw PIN. */
    val pinHash: String? = null,
    val biometricUnlock: Boolean = true,
    val trustedHosts: List<String> = emptyList(),
    /** hostId → SHA-256 certificate fingerprint (hex) for trust-on-first-use. */
    val trustedCertFingerprints: Map<String, String> = emptyMap(),
    /** Imported pairing certificates keyed by their stable host identity. */
    val pairingCertificates: Map<String, String> = emptyMap(),
    val auditLogging: Boolean = false,
    /**
     * Nothing by default, like Chrome Remote Desktop and AnyDesk: a locked screen can't be
     * captured, so locking after a dropped connection would lock you out of your own computer.
     */
    val onDisconnectAction: HostPowerAction = HostPowerAction.NONE,
    /** CIDR allowlist enforced at the QUIC accept boundary (e.g. "192.168.1.0/24"). Empty = allow all. */
    val allowCidrList: List<String> = emptyList(),
    /** Hard cap on a single session's duration in minutes; 0 = unlimited. */
    val maxSessionMinutes: Int = 0,
    /** Auto-disconnect after this many idle minutes; 0 = unlimited. */
    val idleTimeoutMinutes: Int = 0,
)

@Serializable
data class FeatureFlags(
    val hotCorners: Boolean = true,
    val onDisconnect: Boolean = true,
    val multiDisplay: Boolean = true,
    val fileDragDrop: Boolean = true,
    val collaboration: Boolean = false,
    val sessionRecording: Boolean = true,
    /** When false, sessions negotiate without bidirectional audio. */
    val sessionAudio: Boolean = true,
    val aiAssist: Boolean = false,
    val printing: Boolean = false,
    val usbPassthrough: Boolean = false,
    /**
     * Experimental "screen for this device" actions (the LUMINA-1 headless output):
     * "Make a screen for this device", "Open on this device", "Back to the computer's
     * screen". Config-file only, default off; the host-side plumbing stays intact.
     */
    val virtualDisplayLab: Boolean = false,
    /**
     * Experimental lock-screen password box that types into hyprlock over the stream.
     * Config-file only, default off; the locked indicator and the stream keyboard remain.
     */
    val unlockLab: Boolean = false,
    /**
     * Host companion capability opt-ins for the desktop app's managed sharing start
     * (--allow-app-launch/--allow-theme/--allow-system). Config-file only, default off;
     * they are host UPPER bounds - a device still needs the scope granted at pairing.
     */
    val hostAllowAppLaunch: Boolean = false,
    val hostAllowTheme: Boolean = false,
    val hostAllowSystem: Boolean = false,
    /** Enables interaction event logs, verbose host output, and other debug surfaces. */
    val developerMode: Boolean = false,
)

@Serializable
data class PluginSettings(val enabled: List<String> = emptyList(), val marketplaceUrl: String? = null, val sandboxed: Boolean = true)


/** Passwords without an issuing route are intentionally unusable. */
fun LuminaConfig.relayRoutingPasswordFor(deviceId: String, relayUrl: String): String? {
    val endpoint = relayUrl.trim().trimEnd('/')
    return viewer.relayConnectPassword?.takeIf {
        viewer.relayConnectDeviceId == deviceId && viewer.relayConnectUrl?.trim()?.trimEnd('/') == endpoint
    } ?: connectivity.relayDevicePassword?.takeIf {
        connectivity.relayDeviceId == deviceId && connectivity.relayUrl?.trim()?.trimEnd('/') == endpoint
    }
}
