package com.lumina.ui.viewmodel

import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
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
import com.lumina.engine.protocol.DesktopCompanionPreview
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.sunshine.SunshineServerInfo
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_smart_1080p
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.session.CompanionActionFeedback
import com.lumina.ui.viewmodel.session.LiteralInputInterruption
import com.lumina.ui.viewmodel.session.SessionTextSubmission

/**
 * The whole session screen state, held by ONE Orbit container so every intent
 * still reduces a consistent snapshot. It is split into cohesive slices; the
 * view model exposes each slice as its own [kotlinx.coroutines.flow.StateFlow]
 * (see [SessionViewModel.connectionState] and friends), so UI that renders one
 * slice does not recompose when an unrelated slice changes.
 */
data class SessionUiState(
    val connection: SessionConnectionState = SessionConnectionState(),
    val input: SessionInputState = SessionInputState(),
    val display: SessionDisplayState = SessionDisplayState(),
    val transfers: SessionTransferState = SessionTransferState(),
    val companion: SessionCompanionState = SessionCompanionState(),
    val media: SessionMediaState = SessionMediaState(),
    val tools: SessionToolsState = SessionToolsState(),
    val performance: SessionPerformanceState = SessionPerformanceState(),
    val video: SessionVideoState = SessionVideoState(),
)

/** Which computer this session targets, how it is reached, and where the connection lifecycle stands. */
data class SessionConnectionState(
    val hostId: String = "",
    val hostDisplayName: String = "",
    val connectionPath: ConnectivityPath? = null,
    val resolvedEndpoint: String? = null,
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val errorMessage: UiText? = null,
    /** Asking the computer to let this device in, while its answer is pending or after a no. */
    val accessAsk: AccessAskUi? = null,
    val pendingCertTrust: PendingCertTrust? = null,
    val pendingVncAuth: PendingVncAuth? = null,
    val pendingRdpAuth: PendingRdpAuth? = null,
    val isVncSession: Boolean = false,
    val isRdpSession: Boolean = false,
    val isGliffSession: Boolean = false,
    /** VNC session targeting macOS Screen Sharing — enables Touch Bar controls. */
    val macVncTarget: Boolean = false,
    /** When non-null, the viewer is waiting in the relay's connection queue at
     * this 1-based position; null once promoted to an active session. */
    val queuePosition: Int? = null,
    /** True when this session was opened as the video-free desktop companion. */
    val companionMode: Boolean = false,
    /** The computer is reached only through its Sunshine server: video and input, no desktop controls. */
    val sunshineOnly: Boolean = false,
    /** An owner browser invitation cannot be elevated to remote computer control. */
    val browserScreenViewOnly: Boolean = false,
    /** Native QUIC uses the same deck without Sunshine pairing or stream state. */
    val nativeVideoSession: Boolean = false,
) {
    val supportsCompanionDeck: Boolean
        get() = !isVncSession && !isRdpSession && !isGliffSession && !browserScreenViewOnly

    val supportsLuminaTools: Boolean
        get() = !isVncSession && !isRdpSession && !isGliffSession && !sunshineOnly && !browserScreenViewOnly
}

fun SessionConnectionState.supportsRemoteFiles(transfers: SessionTransferState): Boolean =
    !isGliffSession && !sunshineOnly && !browserScreenViewOnly && (!isVncSession || transfers.vncSftpAvailable)

/** How this viewer may drive the remote computer, and the input surfaces it has open. */
data class SessionInputState(
    val pointerMode: RemotePointerMode = RemotePointerMode.TRACKPAD,
    /** When true, the stream is view-only — no mouse, tap, or keyboard input is sent to the host. */
    val watchOnlyMode: Boolean = false,
    /** Viewer-side permission profile enforced before dispatching input/files/clipboard. */
    val permissions: SessionPermissions = SessionPermissions(),
    /** A pending interactive permission request awaiting the host's decision. */
    val pendingPermissionRequest: PendingPermissionRequest? = null,
    /** When true, viewer scroll wheel direction is inverted (natural scrolling). */
    val reverseScroll: Boolean = false,
    val keyboardSheetVisible: Boolean = false,
    val touchBarSheetVisible: Boolean = false,
    /**
     * ONE updatable raw-input interruption line (4c): repeated failed or
     * uncertain literal batches update this state instead of stacking a
     * snackbar per batch; the per-batch diagnostics live behind Details.
     */
    val literalInputInterruption: LiteralInputInterruption? = null,
)

/** Which remote display is shown and how the picture is framed in this window. */
data class SessionDisplayState(
    val displays: List<RemoteDisplay> = emptyList(),
    val selectedDisplayIndex: Int = 0,
    /** Retained across unplug/reordering; -1 above means this output is unavailable. */
    val selectedDisplayName: String? = null,
    val displayPickerVisible: Boolean = false,
    val toolbarVisible: Boolean = true,
    val viewportPreset: ViewportPreset = ViewportPreset.Full,
    val viewportPresetBarVisible: Boolean = false,
    val availableViewportPresets: List<ViewportPreset> = ViewportPreset.defaults,
    /** Bilinear filtering when scaling the stream to the viewer window. */
    val smoothScaling: Boolean = true,
)

/** Clipboard sync, file transfers and the remote file browser. */
data class SessionTransferState(
    val clipboardPreview: UiText? = null,
    val clipboardSyncActive: Boolean = false,
    val fileTransfers: List<FileTransferProgress> = emptyList(),
    val exportingReceivedFileTokens: Set<String> = emptySet(),
    val finderVisible: Boolean = false,
    val finderLoading: Boolean = false,
    val finderListing: RemoteDirectoryListing? = null,
    val vncSftpAvailable: Boolean = false,
    val rdpSftpAvailable: Boolean = false,
)

/** The desktop companion deck: the host's windows and workspaces, actions on them, and typed text. */
data class SessionCompanionState(
    val companionDeckVisible: Boolean = false,
    val companionFavorites: List<CompanionFavorite> = emptyList(),
    val companionDeckLayout: CompanionDeckLayout = CompanionDeckLayout.AUTO,
    val companionSnapshot: DesktopCompanionSnapshot? = null,
    /**
     * Session-owned submitted-text bookkeeping (N03), keyed by composer target:
     * every submission awaits proof of delivery, so the keyboard survives
     * close/reopen and a second submission never replaces the first pending.
     */
    val companionTextSubmissions: Map<String, List<SessionTextSubmission>> = emptyMap(),
    /**
     * Operation ids the user explicitly removed (Discard/Edit). A settle that
     * lands after a history wipe re-inserts its record as the only copy of
     * the text — never when the user deliberately discarded it.
     */
    val dismissedTextOpIds: Set<String> = emptySet(),
    val companionLoading: Boolean = false,
    val companionPreviewLoading: Boolean = false,
    val companionPreview: DesktopCompanionPreview? = null,
    val companionPreviewError: UiText? = null,
    val companionFeedback: CompanionActionFeedback? = null,
    val companionErrorMessage: UiText? = null,
    /** Per-computer consent for reading host-notification content (N06): false strips bodies from every snapshot entering state. */
    val notificationContentEnabled: Boolean = false,
)

/** Together mode, computer sound, recording and screenshots. */
data class SessionMediaState(
    val collaborationSupported: Boolean = false,
    val collaborationEnabled: Boolean = false,
    val collaboratorCursors: Map<String, CollaboratorCursor> = emptyMap(),
    val audioSupported: Boolean = false,
    val audioEnabled: Boolean = false,
    val recordingSupported: Boolean = false,
    val recordingEnabled: Boolean = false,
    /** Bridge (VNC/RDP) sessions record viewer video only; native sessions include negotiated audio. */
    val partialRecording: Boolean = false,
    /** While true, a screenshot capture is in flight (disables the button). */
    val screenshotBusy: Boolean = false,
)

/** Chat and TCP tunnels. */
data class SessionToolsState(
    /** In-session chat messages exchanged with the host. */
    val chatMessages: List<ChatMessage> = emptyList(),
    /** When true, the chat side-panel is shown over the stream. */
    val chatVisible: Boolean = false,
    /** When true, the TCP tunnel management sheet is shown. */
    val tunnelSheetVisible: Boolean = false,
    /** Ids of currently active SOCKS5 tunnels. */
    val tunnels: List<String> = emptyList(),
)

/** Stream quality and the metrics the diagnostics surfaces render. */
data class SessionPerformanceState(
    val metrics: StreamMetrics = StreamMetrics(),
    val streamQualityLabel: UiText = uiText(Res.string.msg_smart_1080p),
    /** Whether adaptive quality is active for this session (non-bridge, setting enabled). */
    val adaptiveQualityActive: Boolean = false,
)

/** Video settings: the Sunshine stream and pairing, and native screen sharing on/off. */
data class SessionVideoState(
    val cursorPresentation: com.lumina.engine.protocol.CursorPresentation = com.lumina.engine.protocol.CursorPresentation.Unspecified,
    val sunshineServerInfo: SunshineServerInfo? = null,
    val sunshineIdentityAvailable: Boolean = false,
    val sunshinePairing: Boolean = false,
    val sunshinePairingPin: String? = null,
    val sunshineErrorMessage: UiText? = null,
    /** The codec selected by the owned Sunshine stream, retained for safe diagnostics only. */
    val sunshineSelectedCodec: VideoCodec? = null,
    /** Video is enabled for each newly opened session; the Deck can opt out explicitly. */
    val sunshineVideoEnabled: Boolean = true,
    val nativeVideoEnabled: Boolean = true,
    val nativeVideoChanging: Boolean = false,
    val nativeVideoError: UiText? = null,
)

data class PendingCertTrust(val hostId: String, val displayName: String, val fingerprint: String)

data class PendingVncAuth(
    val hostId: String,
    val displayName: String,
    val authMode: VncAuthMode,
    val username: String? = null,
    /** The computer turned down the last name and password: say so, and let both be changed. */
    val rejected: Boolean = false,
)

data class PendingRdpAuth(
    val hostId: String,
    val displayName: String,
    val username: String? = null,
    val domain: String? = null,
    val rejected: Boolean = false,
)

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

    data class ShowToast(val message: UiText) : SessionSideEffect
}

/** "Ask to connect": what the connect dialog shows while the computer's person decides. */
data class AccessAskUi(
    val hostName: UiText,
    /** Six digits ("123 456") both screens show for this request; null while reaching it. */
    val code: String? = null,
    /** Set when the answer was no, or the computer couldn't be reached. */
    val error: UiText? = null,
    /** The person said no (rather than the computer being unreachable or saving failing). */
    val declined: Boolean = false,
)
