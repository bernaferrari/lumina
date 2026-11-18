package com.lumina.engine.protocol

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.rust.VideoFrameKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Abstract protocol engine — concrete implementations delegate hot paths to Rust via FFI.
 * Supports runtime swapping: QUIC+AV1 (native) ↔ VNC/RDP/WebRTC (fallback).
 */
interface ProtocolEngine {
    val transport: TransportType
    val isConnected: Boolean

    /** Actual authenticated peer, available only after connect succeeds; never a routing hint. */
    val connectedEndpoint: String? get() = null

    suspend fun connect(session: NegotiatedSession): Result<Unit>

    suspend fun connectDesktopCompanion(session: NegotiatedSession): Result<Unit> =
        unsupportedProtocolOperation("Companion mode requires a direct Lumina connection")

    suspend fun disconnect(): Result<Unit>

    /**
     * Records app visibility without performing I/O. Recovery-capable engines pause automatic
     * retry admission while backgrounded; explicit connection and native teardown remain caller-owned.
     * Repeated notifications are idempotent and do not create additional recovery workers.
     */
    fun setAppForeground(foreground: Boolean) = Unit

    /** Incoming decoded video frames (RGBA or GPU texture handle per platform). */
    fun observeVideoFrames(): Flow<VideoFrame>

    /** Stream health metrics updated every ~1s. */
    fun observeMetrics(): Flow<StreamMetrics>

    /**
     * Host idle-but-healthy heartbeats as individual, never-conflated
     * events: every heartbeat the engine receives is recorded before the
     * metrics StateFlow can suppress it — consecutive heartbeats on a
     * static desktop are equal values. Engines whose host never sends the
     * statement emit nothing here.
     */
    fun observeHostIdle(): Flow<HostIdleObservation> = emptyFlow()

    /**
     * Token of the engine's current connection session (moved by every
     * connect attempt and teardown). Idle-heartbeat events carry the
     * generation they belong to, so a consumer can reject a heartbeat that
     * raced a session replacement. Engines without session tracking report
     * a constant.
     */
    val sessionGeneration: Long get() = 0L

    /** Remote host displays (populated after connect). */
    fun observeDisplays(): Flow<List<RemoteDisplay>> = emptyFlow()

    /** Clipboard content received from the remote host (text and/or image). */
    fun observeClipboard(): Flow<ClipboardPayload> = emptyFlow()

    /** Bounded retained transfer snapshots, including terminal outcomes. */
    fun observeFileTransfers(): Flow<List<FileTransferProgress>> = kotlinx.coroutines.flow.flowOf(emptyList())

    fun observeRemoteCursor(): Flow<RemoteCursor?> = kotlinx.coroutines.flow.flowOf(null)

    /** Explicit authenticated host mode; absence never means embedded. */
    val cursorPresentation: CursorPresentation get() = CursorPresentation.Unspecified

    /** Remote collaborator cursor positions. */
    fun observeCollaboratorCursors(): Flow<CollaboratorCursor> = emptyFlow()

    /** Remote collaborator join/leave events. */
    fun observeCollaboratorParticipants(): Flow<CollaboratorParticipant> = emptyFlow()

    /** Incoming audio frames from the remote host. */
    fun observeRemoteAudio(): Flow<AudioFrame> = emptyFlow()

    /** Chat messages received from the remote host (text, fromHost, epoch millis). */
    fun observeChat(): Flow<ChatMessage> = emptyFlow()

    /**
     * Mid-session connection lifecycle events (reconnect attempts, unrecoverable
     * failures). Engines without recovery support emit nothing; default is an
     * empty flow so existing implementations stay source-compatible.
     */
    fun observeConnectionEvents(): Flow<ConnectionEvent> = emptyFlow()

    /** Permission requests received from the peer (viewer asks host to elevate a
     * denied action, or the host pushes an elevation prompt). */
    fun observePermissionRequests(): Flow<PermissionRequest> = emptyFlow()

    /** Permission responses received from the peer (host grants/denies). */
    fun observePermissionResponses(): Flow<PermissionResponse> = emptyFlow()

    suspend fun selectDisplay(index: Int): Result<Unit> =
        unsupportedProtocolOperation("Display selection is unavailable for this transport")

    suspend fun selectDisplay(display: RemoteDisplay): Result<DisplaySelectionOutcome> =
        selectDisplay(display.index).map { DisplaySelectionOutcome.Changed }

    suspend fun sendCollaboratorCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean): Result<Unit> =
        unsupportedProtocolOperation("Collaborator cursors are unavailable for this transport")

    /** Updates only when the viewer has drawn the corresponding picture. */
    fun noteFramePresented(timestampUs: Long?) = Unit

    val presentedFrameTimestampUs: Long? get() = null

    suspend fun sendInputEvent(event: InputEvent): Result<Unit>

    suspend fun sendInputEventForFrame(event: InputEvent, timestampUs: Long?): Result<Unit> =
        sendInputEvent(event)

    suspend fun fetchDesktopCompanion(): Result<DesktopCompanionSnapshot> =
        unsupportedProtocolOperation("Desktop companion is unavailable for this transport")

    /** Read-only decorative assets; never acquires control or replaces desktop state. */
    suspend fun loadCompanionIcons(hashes: List<String>): Result<List<DesktopCompanionAsset>> =
        unsupportedProtocolOperation("Companion icons are unavailable for this transport")

    /** Runtime-only counters; native hosts avoid assembling the desktop for this read. */
    suspend fun fetchStreamPerformance(): Result<DesktopCompanionStreamPerformance> = fetchDesktopCompanion().mapCatching {
        it.streamPerformance ?: error("This computer does not support performance comparison.")
    }

    suspend fun invokeDesktopAction(action: DesktopCompanionAction): Result<DesktopCompanionSnapshot> =
        unsupportedProtocolOperation("Desktop companion is unavailable for this transport")

    /**
     * The same action with its correlated envelope kept: the snapshot plus the
     * host's operation-id echo, so acknowledgments can be matched to the
     * submission that caused them.
     */
    suspend fun invokeDesktopActionCorrelated(action: DesktopCompanionAction): Result<DesktopCompanionActionResult> =
        invokeDesktopAction(action).map { DesktopCompanionActionResult(snapshot = it) }

    suspend fun setDesktopVideoEnabled(enabled: Boolean): Result<Unit> =
        unsupportedProtocolOperation("Desktop companion is unavailable for this transport")

    /**
     * Declare this session's subscription to host-notification CONTENT. The
     * engine attaches the opt-in to every companion request it builds, so
     * the host transmits titles/summaries/bodies only to subscribed
     * sessions (count and availability always flow). Default no-op for
     * transports without desktop companion support.
     */
    fun setNotificationContentSubscription(enabled: Boolean) {}

    suspend fun sendTextInput(text: String): Result<Unit> = sendInputEvent(InputEvent.Text(text))

    suspend fun sendPasteText(text: String): Result<Unit> = sendInputEvent(InputEvent.PasteText(text))

    /** Native hosts apply their per-session direction after receiving raw scroll deltas. */
    val scrollDirectionHandledByHost: Boolean get() = false

    /** Features always act on this engine's authenticated session; adapters fail explicitly when unsupported. */
    suspend fun sendChat(text: String): Result<Unit> = unsupportedProtocolOperation("Chat is unavailable for this transport")

    suspend fun captureScreenshot(): Result<VideoFrame> = unsupportedProtocolOperation("Screenshots are unavailable for this transport")

    suspend fun sendWhiteboard(pathsJson: String): Result<Unit> =
        unsupportedProtocolOperation("Shared drawing is unavailable for this transport")

    /** True only when the authenticated peer explicitly advertises this action. */
    val supportsSwitchSides: Boolean get() = false

    val supportsSessionTransfer: Boolean get() = false

    suspend fun requestSwitchSides(): Result<Unit> = unsupportedProtocolOperation("Switching sides is unavailable for this transport")

    suspend fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?): Result<Unit> =
        unsupportedProtocolOperation("Session transfer is unavailable for this transport")

    suspend fun startVpnTunnel(configJson: String): Result<Unit> = unsupportedProtocolOperation("VPN is unavailable for this transport")

    suspend fun stopVpnTunnel(): Result<Unit> = unsupportedProtocolOperation("VPN is unavailable for this transport")

    suspend fun openTcpTunnel(localPort: Int): Result<String> = unsupportedProtocolOperation("Tunnels are unavailable for this transport")

    suspend fun closeTcpTunnel(tunnelId: String): Result<Unit> = unsupportedProtocolOperation("Tunnels are unavailable for this transport")

    suspend fun listTcpTunnels(): Result<List<String>> = unsupportedProtocolOperation("Tunnels are unavailable for this transport")

    suspend fun setReverseScroll(enabled: Boolean): Result<Unit> =
        unsupportedProtocolOperation("Host scroll direction is unavailable for this transport")

    suspend fun sendPowerAction(action: PowerAction): Result<Unit> =
        unsupportedProtocolOperation("Power actions are not available for this transport")

    suspend fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String): Result<Unit> =
        unsupportedProtocolOperation("Stream configuration is unavailable for this transport")

    /** Ask the peer to grant an action the local profile currently denies. */
    suspend fun sendPermissionRequest(action: String, reason: String): Result<Unit> =
        unsupportedProtocolOperation("Permission requests are unavailable for this transport")

    /** Reply to a permission request: grant (once/always) or deny. */
    suspend fun sendPermissionResponse(action: String, granted: Boolean, scope: PermissionScope): Result<Unit> =
        unsupportedProtocolOperation("Permission responses are unavailable for this transport")

    suspend fun sendClipboard(data: ClipboardPayload): Result<Unit>

    suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle>

    /** Cancels one transfer; a retry requires a fresh source selection and creates a new task. */
    suspend fun cancelFileTransfer(transferId: String): Result<Unit> =
        unsupportedProtocolOperation("File transfer cancellation is unavailable for this transport")

    suspend fun listRemoteDirectory(path: String = ""): Result<RemoteDirectoryListing> =
        unsupportedProtocolOperation("Remote finder unavailable")

    suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> =
        unsupportedProtocolOperation("Remote finder unavailable")

    suspend fun downloadRemoteFolder(remotePath: String): Result<FileTransferHandle> =
        unsupportedProtocolOperation("Folder download is unavailable for this transport")

    suspend fun uploadFolderToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> =
        unsupportedProtocolOperation("Folder upload is unavailable for this transport")

    suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> =
        unsupportedProtocolOperation("Upload to a remote directory is unavailable for this transport")

    suspend fun startAudio(): Result<Unit>

    suspend fun stopAudio(): Result<Unit>

    suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit>
}

/** Optional peer actions advertised in the existing companion capability list. Unknown hosts opt out. */
const val SWITCH_SIDES_CAPABILITY = "switch_sides"
const val SESSION_TRANSFER_CAPABILITY = "session_transfer"

fun DesktopCompanionSnapshot.supportsSessionAction(action: String): Boolean = supported && action in capabilities

/** Stable categories for an operation result without changing the Result<T> API. */
enum class ProtocolOperationFailureKind {
    UNSUPPORTED,
    DENIED,
    UNAVAILABLE,
    FAILED,
}

/** Marker carried by typed protocol operation failures. */
interface ProtocolOperationFailure {
    val kind: ProtocolOperationFailureKind
}

/** A capability was requested from an adapter that does not implement it. */
class UnsupportedProtocolOperation(message: String) :
    UnsupportedOperationException(message),
    ProtocolOperationFailure {
    override val kind: ProtocolOperationFailureKind = ProtocolOperationFailureKind.UNSUPPORTED
}

/** The peer or local permission policy explicitly rejected the operation. */
class DeniedProtocolOperation(message: String) :
    IllegalStateException(message),
    ProtocolOperationFailure {
    override val kind: ProtocolOperationFailureKind = ProtocolOperationFailureKind.DENIED
}

/** The operation is implemented, but the adapter is not currently usable. */
class UnavailableProtocolOperation(message: String) :
    IllegalStateException(message),
    ProtocolOperationFailure {
    override val kind: ProtocolOperationFailureKind = ProtocolOperationFailureKind.UNAVAILABLE
}

/** The adapter attempted the operation, but the peer or backend reported failure. */
class FailedProtocolOperation(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause),
    ProtocolOperationFailure {
    override val kind: ProtocolOperationFailureKind = ProtocolOperationFailureKind.FAILED
}

/** Keep unsupported capabilities distinguishable from transport, permission, and timeout errors. */
internal fun <T> unsupportedProtocolOperation(message: String): Result<T> = Result.failure(UnsupportedProtocolOperation(message))

/**
 * Reject commands before they reach a bridge that may not have an active
 * transport. Native bridge methods are intentionally side-effecting and some
 * platform implementations cannot distinguish a disconnected no-op from a
 * sent command, so the adapter owns this truthfulness check.
 */
internal fun ProtocolEngine.requireConnected(operation: String) {
    if (!isConnected) {
        throw UnavailableProtocolOperation(
            "$operation requires an active ${transport.name} connection",
        )
    }
}

interface ProtocolEngineFactory {
    fun create(transport: TransportType, capabilities: Capability): ProtocolEngine

    fun supportedTransports(): List<TransportType>
}

data class VideoFrame(
    val width: Int,
    val height: Int,
    val timestampUs: Long,
    val data: ByteArray,
    val stride: Int,
    val format: PixelFormat = PixelFormat.RGBA,
    val nativeSessionGeneration: Long = 0L,
    val kind: VideoFrameKind = VideoFrameKind.DecodedPicture,
) {
    val isDecodedPicture: Boolean get() = kind == VideoFrameKind.DecodedPicture

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoFrame) return false
        return width == other.width &&
            height == other.height &&
            timestampUs == other.timestampUs &&
            nativeSessionGeneration == other.nativeSessionGeneration &&
            kind == other.kind
    }

    override fun hashCode(): Int =
        31 * (31 * width + height + timestampUs.hashCode()) + nativeSessionGeneration.hashCode() + kind.hashCode()
}

enum class PixelFormat { RGBA, NV12, BGRA }

data class AudioFrame(val samples: ByteArray, val sampleRate: Int, val channels: Int, val timestampUs: Long)

/** A chat message exchanged over the session control channel. */
data class ChatMessage(
    val text: String,
    /** True when the message originated on the host side. */
    val fromHost: Boolean,
    /** Wall-clock epoch milliseconds. */
    val timestampMs: Long,
)

/** Mid-session connection lifecycle events emitted by engines with recovery. */
sealed interface ConnectionEvent {
    /** A reconnect attempt is starting (1-based attempt number). */
    data class Reconnecting(val attempt: Int) : ConnectionEvent

    /** The current engine completed a native recovery and can accept input again. */
    data object Reconnected : ConnectionEvent

    /** The owned native QUIC transport closed unexpectedly; retry policy belongs to the session UI. */
    data object ConnectionLost : ConnectionEvent

    /** Reconnect budget exhausted or no session to retry — the session is lost. */
    data class UnrecoverableError(val cause: Throwable) : ConnectionEvent
}

/** A request to elevate a denied action, exchanged over the control channel. */
data class PermissionRequest(
    /** Action key — one of [com.lumina.domain.security.PermissionActions]. */
    val action: String,
    /** Free-form viewer-supplied justification. */
    val reason: String,
)

/** Scope of a granted permission: a single use, or the rest of the session. */
enum class PermissionScope { ONCE, ALWAYS }

/** The host's decision on a viewer's permission request. */
data class PermissionResponse(val action: String, val granted: Boolean, val scope: PermissionScope)

/** A remote power action the viewer can request the host perform (reboot,
 * shutdown, lock, logoff). [wireName] is the value sent over the control channel. */
enum class PowerAction(val wireName: String) {
    REBOOT("reboot"),
    SHUTDOWN("shutdown"),
    LOCK("lock"),
    LOGOFF("logoff"),
}

sealed interface InputEvent {
    /**
     * Absolute pointer move in the sender's reference frame.
     *
     * [refWidth]/[refHeight] carry that frame's full dimensions on the wire
     * (serialized only when present, always as a pair in practice): the host
     * maps the position from the CARRIED reference into the selected display.
     * Absent fields keep the legacy interpretation — the position is read in
     * the host's stream-configuration space — so older hosts and viewers
     * interoperate unchanged.
     */
    data class MouseMove(val x: Int, val y: Int, val refWidth: Int? = null, val refHeight: Int? = null) : InputEvent

    data class MouseButton(val button: Int, val pressed: Boolean) : InputEvent

    data class MouseScroll(val deltaX: Int, val deltaY: Int) : InputEvent

    data class Key(val keyCode: Int, val pressed: Boolean, val modifiers: Int = 0) : InputEvent

    /** Unicode text typed on the remote host (virtual keyboard / IME). */
    data class Text(val text: String) : InputEvent

    /**
     * Paste block onto the remote host (sets host clipboard + Cmd/Ctrl+V).
     * Preserves newlines — ideal for terminals and multi-line snippets.
     */
    data class PasteText(val text: String) : InputEvent

    data class Touch(val pointerId: Int, val x: Float, val y: Float, val action: TouchAction) : InputEvent

    data class Stylus(val x: Float, val y: Float, val pressure: Float, val tiltX: Float, val tiltY: Float, val action: TouchAction) :
        InputEvent
}

enum class TouchAction { DOWN, MOVE, UP, CANCEL }

data class ClipboardPayload(
    val text: String? = null,
    val files: List<String> = emptyList(),
    val imageBytes: ByteArray? = null,
    val imageMimeType: String? = null,
) {
    val hasImage: Boolean get() = imageBytes != null && imageBytes.isNotEmpty()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ClipboardPayload) return false
        return text == other.text &&
            files == other.files &&
            imageBytes.contentEquals(other.imageBytes) &&
            imageMimeType == other.imageMimeType
    }

    override fun hashCode(): Int {
        var result = text?.hashCode() ?: 0
        result = 31 * result + files.hashCode()
        result = 31 * result + (imageBytes?.contentHashCode() ?: 0)
        result = 31 * result + (imageMimeType?.hashCode() ?: 0)
        return result
    }
}

data class FileTransferRequest(val path: String, val direction: TransferDirection)

enum class TransferDirection { UPLOAD, DOWNLOAD }

data class FileTransferHandle(val id: String, val totalBytes: Long)


internal fun attachPresentedFrame(serialized: String, timestampUs: Long?): String =
    if (timestampUs == null || !serialized.endsWith('}')) serialized
    else serialized.dropLast(1) + ",\"presented_frame_us\":$timestampUs}"
