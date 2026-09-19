package com.luminaflex.engine.rust

import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.protocol.RemoteDirectoryListing
import com.luminaflex.engine.runtime.GeneratedRuntimeIdentity
import com.luminaflex.engine.runtime.RuntimeIdentityProvider
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.koin.core.annotation.Singleton

/**
 * Kotlin wrapper over UniFFI-generated Rust bindings.
 * Platform actuals load the native .so/.dylib/.dll.
 */
@Singleton
expect class RustEngineBridge(
    expectedRuntimeIdentityProvider: RuntimeIdentityProvider = GeneratedRuntimeIdentity.provider,
) {
    /** Serialized native identity; validate it before any ABI-dependent call. */
    fun runtimeIdentity(): String

    fun initialize(sessionId: String, relayEndpoint: String?, capabilitiesJson: String)

    fun connect()

    fun disconnect()

    fun startFramePump(callback: (RustVideoFrame) -> Unit)

    fun startMetricsPump(callback: (RustStreamMetrics) -> Unit)

    fun startControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (String, Long, Long) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit = { _, _, _ -> },
    )

    fun sendCollabCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean)

    fun sendWhiteboard(pathsJson: String)

    fun setHostCredential(credential: String?)

    fun setSessionCredential(credential: String?)

    fun startHost(bindAddr: String, certPath: String, fps: Int)

    fun stopHost()

    fun hostIsViewerConnected(): Boolean

    fun hostCurtainEnabled(): Boolean

    fun hostStreamConfig(): com.luminaflex.engine.host.HostStreamRuntimeConfig

    fun hostSendEncodedPacket(width: Int, height: Int, timestampUs: Long, keyframe: Boolean, payload: ByteArray)

    fun hostSendAudio(samples: ByteArray)

    fun sendInput(serialized: String)

    /** Direct-QUIC desktop companion request. Returns the wire response JSON. */
    fun desktopCompanionRequest(actionJson: String): String

    fun sendCurtain(enabled: Boolean)

    fun sendPowerAction(action: String)

    fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String)

    fun sendClipboard(text: String)

    fun sendClipboardPayload(text: String?, mimeType: String?, imageData: ByteArray?)

    fun setIncomingDirectory(path: String)

    fun startFileTransfer(path: String, direction: String): String

    fun startFileTransferTo(path: String, direction: String, remotePath: String?): String

    fun fetchRemoteDirectory(path: String): RemoteDirectoryListing

    fun requestRemoteFileDownload(path: String): String

    fun getDisplays(): List<RemoteDisplay>

    fun fetchDisplays(): List<RemoteDisplay>

    fun selectDisplay(index: Int)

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
        fileProgressCallback: (String, Long, Long) -> Unit,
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

data class RustVideoFrame(val width: Int, val height: Int, val timestampUs: Long, val data: ByteArray, val stride: Int)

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
)

class RustBridgeSerializer {
    private val json = Json { ignoreUnknownKeys = true }

    fun capabilities(capability: Capability, hostAddress: String?, certPath: String?): String {
        val merged =
            buildJsonObject {
                put("transport", JsonPrimitive(capability.transport.name))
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

    fun input(event: InputEvent): String = json.encodeToString(
        when (event) {
            is InputEvent.MouseMove -> mapOf("type" to "mouse_move", "x" to event.x, "y" to event.y)
            is InputEvent.MouseButton ->
                mapOf(
                    "type" to "mouse_button",
                    "button" to event.button,
                    "pressed" to event.pressed,
                )
            is InputEvent.MouseScroll ->
                mapOf(
                    "type" to "mouse_scroll",
                    "dx" to event.deltaX,
                    "dy" to event.deltaY,
                )
            is InputEvent.Key ->
                mapOf(
                    "type" to "key",
                    "code" to event.keyCode,
                    "pressed" to event.pressed,
                    "mods" to event.modifiers,
                )
            is InputEvent.Text ->
                mapOf(
                    "type" to "text",
                    "text" to event.text,
                )
            is InputEvent.PasteText ->
                mapOf(
                    "type" to "paste_text",
                    "text" to event.text,
                )
            is InputEvent.Touch ->
                mapOf(
                    "type" to "touch",
                    "id" to event.pointerId,
                    "x" to event.x,
                    "y" to event.y,
                    "action" to event.action.name,
                )
            is InputEvent.Stylus ->
                mapOf(
                    "type" to "stylus",
                    "x" to event.x,
                    "y" to event.y,
                    "pressure" to event.pressure,
                    "action" to event.action.name,
                )
        },
    )
}
