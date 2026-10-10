package com.lumina.ui.viewmodel

import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.VideoCodec
import com.lumina.domain.model.ViewportPreset
import com.lumina.domain.model.VncAuthMode
import com.lumina.domain.security.SessionPermissions
import com.lumina.engine.protocol.ChatMessage
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.sunshine.SunshineServerInfo

data class SessionUiState(
    val hostId: String = "",
    val hostDisplayName: String = "",
    val connectionPath: ConnectivityPath? = null,
    val resolvedEndpoint: String? = null,
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val errorMessage: String? = null,
    val metrics: StreamMetrics = StreamMetrics(),
    val displays: List<RemoteDisplay> = emptyList(),
    val selectedDisplayIndex: Int = 0,
    val displayPickerVisible: Boolean = false,
    val toolbarVisible: Boolean = true,
    val collaborationSupported: Boolean = false,
    val collaborationEnabled: Boolean = false,
    val collaboratorCursors: Map<String, CollaboratorCursor> = emptyMap(),
    val audioSupported: Boolean = false,
    val audioEnabled: Boolean = false,
    /** Asking the computer to let this device in, while its answer is pending or after a no. */
    val accessAsk: AccessAskUi? = null,
    val recordingSupported: Boolean = false,
    val recordingEnabled: Boolean = false,
    val clipboardPreview: String? = null,
    val clipboardSyncActive: Boolean = false,
    val fileTransfers: List<FileTransferProgress> = emptyList(),
    val exportingReceivedFileTokens: Set<String> = emptySet(),
    val viewportPreset: ViewportPreset = ViewportPreset.Full,
    val viewportPresetBarVisible: Boolean = false,
    val availableViewportPresets: List<ViewportPreset> = ViewportPreset.defaults,
    val streamQualityLabel: String = "Smart · 1080p",
    /** Whether adaptive quality is active for this session (non-bridge, setting enabled). */
    val adaptiveQualityActive: Boolean = false,
    val keyboardSheetVisible: Boolean = false,
    val touchBarSheetVisible: Boolean = false,
    /** VNC session targeting macOS Screen Sharing — enables Touch Bar controls. */
    val macVncTarget: Boolean = false,
    /** Bridge (VNC/RDP) sessions record viewer video only; native sessions include negotiated audio. */
    val partialRecording: Boolean = false,
    val finderVisible: Boolean = false,
    val finderLoading: Boolean = false,
    val finderListing: RemoteDirectoryListing? = null,
    val pointerMode: RemotePointerMode = RemotePointerMode.TRACKPAD,
    val trackpadCursorX: Float = 0.5f,
    val trackpadCursorY: Float = 0.5f,
    /** When true, the stream is view-only — no mouse, tap, or keyboard input is sent to the host. */
    val watchOnlyMode: Boolean = false,
    /** An owner browser invitation cannot be elevated to remote computer control. */
    val browserScreenViewOnly: Boolean = false,
    /** Viewer-side permission profile enforced before dispatching input/files/clipboard. */
    val permissions: SessionPermissions = SessionPermissions(),
    /** When true, a transparent drawing overlay covers the stream for annotations. */
    val annotationMode: Boolean = false,
    /** Bilinear filtering when scaling the stream to the viewer window. */
    val smoothScaling: Boolean = true,
    /** Pinch-zoom scale for tablet viewport (1 = fit). */
    val viewportZoom: Float = 1f,
    val viewportPanX: Float = 0f,
    val viewportPanY: Float = 0f,
    val pendingCertTrust: PendingCertTrust? = null,
    val isVncSession: Boolean = false,
    val isRdpSession: Boolean = false,
    val vncSftpAvailable: Boolean = false,
    val rdpSftpAvailable: Boolean = false,
    val pendingVncAuth: PendingVncAuth? = null,
    val pendingRdpAuth: PendingRdpAuth? = null,
    /** In-session chat messages exchanged with the host. */
    val chatMessages: List<ChatMessage> = emptyList(),
    /** When true, the chat side-panel is shown over the stream. */
    val chatVisible: Boolean = false,
    /** When true, viewer scroll wheel direction is inverted (natural scrolling). */
    val reverseScroll: Boolean = false,
    /** When true, the TCP tunnel management sheet is shown. */
    val tunnelSheetVisible: Boolean = false,
    /** Ids of currently active SOCKS5 tunnels. */
    val tunnels: List<String> = emptyList(),
    /** When true, a host-side VPN tunnel is active for this session. */
    val vpnTunnelActive: Boolean = false,
    /** While true, a screenshot capture is in flight (disables the button). */
    val screenshotBusy: Boolean = false,
    /** When non-null, the viewer is waiting in the relay's connection queue at
     * this 1-based position; null once promoted to an active session. */
    val queuePosition: Int? = null,
    /** A pending interactive permission request awaiting the host's decision. */
    val pendingPermissionRequest: PendingPermissionRequest? = null,
    /** True when this session was opened as the video-free desktop companion. */
    val companionMode: Boolean = false,
    /** The computer is reached only through its Sunshine server: video and input, no desktop controls. */
    val sunshineOnly: Boolean = false,
    val companionDeckVisible: Boolean = false,
    val companionFavorites: List<com.lumina.domain.model.CompanionFavorite> = emptyList(),
    val companionDeckLayout: CompanionDeckLayout = CompanionDeckLayout.AUTO,
    val companionSnapshot: DesktopCompanionSnapshot? = null,
    /**
     * Session-owned submitted-text bookkeeping (N03), keyed by composer target:
     * every submission awaits proof of delivery, so the keyboard survives
     * close/reopen and a second submission never replaces the first pending.
     */
    val companionTextSubmissions: Map<String, List<com.lumina.ui.viewmodel.session.SessionTextSubmission>> = emptyMap(),
    /**
     * ONE updatable raw-input interruption line (4c): repeated failed or
     * uncertain literal batches update this state instead of stacking a
     * snackbar per batch; the per-batch diagnostics live behind Details.
     */
    val literalInputInterruption: com.lumina.ui.viewmodel.session.LiteralInputInterruption? = null,
    /**
     * Operation ids the user explicitly removed (Discard/Edit). A settle that
     * lands after a history wipe re-inserts its record as the only copy of
     * the text — never when the user deliberately discarded it.
     */
    val dismissedTextOpIds: Set<String> = emptySet(),
    val companionLoading: Boolean = false,
    val companionPreviewLoading: Boolean = false,
    val companionPreview: com.lumina.engine.protocol.DesktopCompanionPreview? = null,
    val companionPreviewError: String? = null,
    val companionFeedback: com.lumina.ui.viewmodel.session.CompanionActionFeedback? = null,
    val companionErrorMessage: String? = null,
    /** Per-computer consent for reading host-notification content (N06): false strips bodies from every snapshot entering state. */
    val notificationContentEnabled: Boolean = false,
    val sunshineServerInfo: SunshineServerInfo? = null,
    val sunshineIdentityAvailable: Boolean = false,
    val sunshinePairing: Boolean = false,
    val sunshinePairingPin: String? = null,
    val sunshineErrorMessage: String? = null,
    /** The codec selected by the owned Sunshine stream, retained for safe diagnostics only. */
    val sunshineSelectedCodec: VideoCodec? = null,
    /** Video is enabled for each newly opened session; the Deck can opt out explicitly. */
    val sunshineVideoEnabled: Boolean = true,
    /** Native QUIC uses the same deck without Sunshine pairing or stream state. */
    val nativeVideoSession: Boolean = false,
    val nativeVideoEnabled: Boolean = true,
    val nativeVideoChanging: Boolean = false,
    val nativeVideoError: String? = null,
)

data class PendingCertTrust(val hostId: String, val displayName: String, val fingerprint: String)

data class PendingVncAuth(val hostId: String, val displayName: String, val authMode: VncAuthMode, val username: String? = null)

data class PendingRdpAuth(val hostId: String, val displayName: String, val username: String? = null, val domain: String? = null)

/**
 * A viewer's request to elevate a denied action, surfaced to the host for an
 * interactive Allow Once / Always / Deny decision.
 */
data class PendingPermissionRequest(
    val action: String,
    val reason: String,
    /** Stable id so the host can correlate its response with the request. */
    val requestId: String = "",
)

sealed interface SessionSideEffect {
    data object Disconnected : SessionSideEffect

    data class ShowToast(val message: String) : SessionSideEffect
}

/** "Ask to connect": what the connect dialog shows while the computer's person decides. */
data class AccessAskUi(
    val hostName: String,
    /** The computer's security code, once it identified itself; null while reaching it. */
    val code: String? = null,
    /** Set when the answer was no, or the computer couldn't be reached. */
    val error: String? = null,
    /** The person said no (rather than the computer being unreachable or saving failing). */
    val declined: Boolean = false,
)
