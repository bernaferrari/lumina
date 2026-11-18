package com.lumina.engine.rust

import com.lumina.domain.model.Capability
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.TransportType
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.runtime.GeneratedRuntimeIdentity
import com.lumina.engine.runtime.RuntimeIdentityProvider
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.core.annotation.Singleton

/**
 * Kotlin wrapper over UniFFI-generated Rust bindings.
 * Platform actuals load the native .so/.dylib/.dll.
 */
@Singleton
expect class RustEngineBridge(expectedRuntimeIdentityProvider: RuntimeIdentityProvider = GeneratedRuntimeIdentity.provider) {
    /** Fresh protocol bridge with the same runtime identity gate. Desktop owns its native viewer handle. */
    fun newViewerBridge(): RustEngineBridge

    /** Serialized native identity; validate it before any ABI-dependent call. */
    fun runtimeIdentity(): String

    fun initialize(sessionId: String, relayEndpoint: String?, capabilitiesJson: String)

    fun connect()

    fun connectedEndpoint(): String?

    fun disconnect()

    fun startCursorPump(callback: (RustRemoteCursor) -> Unit)

    fun startFramePump(callback: (RustVideoFrame) -> Unit)

    fun startMetricsPump(callback: (RustStreamMetrics) -> Unit)

    fun startControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit = { _, _, _ -> },
    )

    fun sendCollabCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean)

    fun sendWhiteboard(pathsJson: String)

    fun setSessionCredential(credential: String?)

    fun startHost(bindAddr: String, certPath: String, fps: Int)

    fun stopHost()

    fun configureHostVideo(codec: String, maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int)

    fun createHostInvitation(lifetimeSeconds: Int, permissions: List<String>): String

    fun hostRelayAuthorization(sessionToken: String): String

    fun revokeHostInvitation()

    fun hostTakeKeyframeRequest(): Boolean

    fun hostIsViewerConnected(): Boolean

    fun hostStreamConfig(): com.lumina.engine.host.HostStreamRuntimeConfig

    fun hostSendEncodedPacket(width: Int, height: Int, timestampUs: Long, keyframe: Boolean, payload: ByteArray)

    fun hostSendAudio(samples: ByteArray)

    fun sendInput(serialized: String)

    /** Direct-QUIC desktop companion request. Returns the wire response JSON. */
    fun desktopCompanionRequest(actionJson: String): String

    fun sendPowerAction(action: String)

    fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String)

    fun sendClipboard(text: String)

    fun sendClipboardPayload(text: String?, mimeType: String?, imageData: ByteArray?)

    fun setIncomingDirectory(path: String)

    fun startFileTransfer(path: String, direction: String): String

    fun startFileTransferTo(path: String, direction: String, remotePath: String?): String

    fun fetchRemoteDirectory(path: String): RemoteDirectoryListing

    fun requestRemoteFileDownload(path: String): String

    fun requestRemoteFolderDownload(path: String, cacheDirectory: String): String

    fun uploadFolder(path: String, destination: String): String

    fun fileTransfers(): List<FileTransferProgress>

    fun cancelFileTransfer(transferId: String)

    fun getDisplays(): List<RemoteDisplay>

    fun fetchDisplays(): List<RemoteDisplay>

    fun selectDisplay(index: Int)

    fun selectDisplayConfirmed(index: Int, name: String): Long

    fun startAudio()

    fun stopAudio()

    fun sendAudio(samples: ByteArray)

    fun serializeCapabilities(capability: Capability, hostAddress: String?, certPath: String?): String

    fun serializeInput(event: InputEvent): String

    fun certFingerprint(certPath: String): String

    fun webrtcConnect(signalingUrl: String, sessionId: String, sessionToken: String?, certPath: String, stunUrl: String?)

    fun webrtcConnectHost(signalingUrl: String, sessionId: String, sessionToken: String?, stunUrl: String?)

    fun webrtcDisconnect()

    fun webrtcIsConnected(): Boolean

    fun webrtcSendInput(serialized: String)

    fun startWebrtcFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit)

    fun startWebrtcControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit = { _, _, _ -> },
    )

    fun sendChat(text: String)

    fun captureScreenshot(): RustVideoFrame

    fun requestSwitchSides()

    fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?)

    fun startVpnTunnel(configJson: String)

    fun stopVpnTunnel()

    fun setReverseScroll(enabled: Boolean)

    fun tcpTunnelOpen(localPort: Int): String

    fun tcpTunnelClose(tunnelId: String)

    fun tcpTunnelList(): List<String>

    fun secretSeal(key: ByteArray, plaintext: ByteArray): ByteArray

    fun secretOpen(key: ByteArray, ciphertext: ByteArray): ByteArray
}

/** Sends Unicode text to the remote host via the FFI text-input path. */
expect fun RustEngineBridge.sendTextInput(text: String)

/** Configuration announces geometry to attach a surface; it is never a decoded picture. */
enum class VideoFrameKind { DecodedPicture, SurfaceConfiguration }

data class RustVideoFrame(
    val width: Int,
    val height: Int,
    val timestampUs: Long,
    val data: ByteArray,
    val stride: Int,
    val nativeSessionGeneration: Long = 0L,
    val kind: VideoFrameKind = VideoFrameKind.DecodedPicture,
)

data class RustStreamMetrics(
    val latencyMs: Double,
    val fps: Double,
    val bitrateKbps: Double,
    val packetLoss: Double,
    val jitterMs: Double,
    val deliveredFrames: Long = 0,
    val deliveredFps: Double = 0.0,
    val decodedFrames: Long = 0,
    val decodedFps: Double = 0.0,
    val presentedFrames: Long = 0,
    val presentedFps: Double = 0.0,
    val frameAgeMs: Double = 0.0,
    val queueDepth: Int = 0,
    val queueCapacity: Int = 0,
    val backpressureMs: Double = 0.0,
    val backpressureEvents: Long = 0,
    /** Host idle-but-healthy production statement relay; false on measurements. */
    val desktopIdleHealthy: Boolean = false,
)

/**
 * Builds the JSON Rust parses at the FFI boundary. Both shapes are pinned by
 * golden vectors shared with Rust (`shared/test-vectors/input-wire.json` and
 * `capabilities.json`): Rust parses them strictly (`lumina_core::input_wire`,
 * `CapabilitySet`) and the Kotlin tests require byte-identical output, so a
 * rename on either side fails CI instead of silently dropping input or
 * falling back to default capabilities.
 */
class RustBridgeSerializer {
    private val json = Json { ignoreUnknownKeys = true }

    fun capabilities(capability: Capability, hostAddress: String?, certPath: String?): String {
        val merged =
            buildJsonObject {
                put("transport", JsonPrimitive(capability.transport.rustWireName))
                put("video_codec", JsonPrimitive(capability.videoCodec.name))
                put("audio_codec", JsonPrimitive(capability.audioCodec.name))
                put("bidirectional_audio", JsonPrimitive(capability.bidirectionalAudio))
                put("bidirectional_video", JsonPrimitive(capability.bidirectionalVideo))
                put("file_transfer", JsonPrimitive(capability.fileTransfer))
                put("clipboard_files", JsonPrimitive(capability.clipboardFiles))
                put("collaboration", JsonPrimitive(capability.collaboration))
                put("recording", JsonPrimitive(capability.recording))
                put("printing", JsonPrimitive(capability.printing))
                put("max_fps", JsonPrimitive(capability.maxFps))
                put("max_width", JsonPrimitive(capability.maxResolution.width))
                put("max_height", JsonPrimitive(capability.maxResolution.height))
                put("bitrate_kbps", JsonPrimitive(capability.targetBitrateKbps))
                put("color_space", JsonPrimitive(capability.colorSpace.name))
                put("e2ee", JsonPrimitive(capability.e2ee))
                hostAddress?.let { put("host_addr", JsonPrimitive(it)) }
                certPath?.let { put("cert_path", JsonPrimitive(it)) }
            }
        return json.encodeToString(JsonObject(merged))
    }

    /**
     * One wire input event as the JSON the host's MSG_INPUT path parses.
     * Keys are emitted in a fixed order (type first, then payload fields,
     * reference dimensions last) so the bytes are stable enough to golden-test
     * across the Kotlin/Rust boundary. Mouse moves carry `ref_width`/
     * `ref_height` only when the sender resolved a reference frame — the
     * legacy payload shape (no reference fields) stays byte-identical.
     */
    fun input(event: InputEvent): String = json.encodeToString(
        when (event) {
            is InputEvent.MouseMove -> buildJsonObject {
                put("type", "mouse_move")
                put("x", event.x)
                put("y", event.y)
                event.refWidth?.let { put("ref_width", it) }
                event.refHeight?.let { put("ref_height", it) }
            }
            is InputEvent.MouseButton -> buildJsonObject {
                put("type", "mouse_button")
                put("button", event.button)
                put("pressed", event.pressed)
            }
            is InputEvent.MouseScroll -> buildJsonObject {
                put("type", "mouse_scroll")
                put("dx", event.deltaX)
                put("dy", event.deltaY)
            }
            is InputEvent.Key -> buildJsonObject {
                put("type", "key")
                put("code", event.keyCode)
                put("pressed", event.pressed)
                put("mods", event.modifiers)
            }
            is InputEvent.Text -> buildJsonObject {
                put("type", "text")
                put("text", event.text)
            }
            is InputEvent.PasteText -> buildJsonObject {
                put("type", "paste_text")
                put("text", event.text)
            }
            is InputEvent.Touch -> buildJsonObject {
                put("type", "touch")
                put("id", event.pointerId)
                put("x", event.x)
                put("y", event.y)
                put("action", event.action.name)
            }
            is InputEvent.Stylus -> buildJsonObject {
                put("type", "stylus")
                put("x", event.x)
                put("y", event.y)
                put("pressure", event.pressure)
                put("action", event.action.name)
            }
        },
    )
}

/** Rust `TransportKind` spelling (SCREAMING_SNAKE_CASE of its variant names). */
private val TransportType.rustWireName: String
    get() = when (this) {
        TransportType.QUIC -> "QUIC"
        TransportType.WEBRTC -> "WEB_RTC"
        TransportType.WEBTRANSPORT -> "WEB_TRANSPORT"
        TransportType.MOQ -> "MOQ"
        TransportType.VNC -> "VNC"
        TransportType.RDP -> "RDP"
        TransportType.GLIFF -> "GLIFF"
        TransportType.RELAY -> "RELAY"
    }

data class RustRemoteCursor(
    val displayIndex: Int,
    val visible: Boolean,
    val x: Float,
    val y: Float,
    val width: Int,
    val height: Int,
    val hotspotX: Int,
    val hotspotY: Int,
    val rgba: ByteArray,
    val reset: Boolean,
)
