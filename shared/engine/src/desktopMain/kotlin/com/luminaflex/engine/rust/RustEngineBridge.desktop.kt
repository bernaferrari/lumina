package com.luminaflex.engine.rust

import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.engine.host.HostStreamRuntimeConfig
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.runtime.RuntimeIdentityGate
import com.luminaflex.engine.runtime.RuntimeIdentityProvider
import com.luminaflex.engine.security.bindSecretCipherBackend
import org.koin.core.annotation.Singleton
import uniffi.lumina_ffi.AudioCallback
import uniffi.lumina_ffi.ChatCallback
import uniffi.lumina_ffi.ClipboardCallback
import uniffi.lumina_ffi.CollabCallback
import uniffi.lumina_ffi.FileTransferCallback
import uniffi.lumina_ffi.FrameCallback
import uniffi.lumina_ffi.MetricsCallback
import uniffi.lumina_ffi.NativeViewerSession

@Singleton
actual class RustEngineBridge actual constructor(
    private val expectedRuntimeIdentityProvider: RuntimeIdentityProvider,
) {
    private val serializer = RustBridgeSerializer()

    /**
     * Desktop QUIC owns a native session handle for its entire initialized
     * lifetime. The legacy free-function facade remains available below only
     * for shared methods that are also used by WebRTC before a QUIC handle
     * exists.
     */
    @Volatile
    private var viewerSession: NativeViewerSession? = null

    init {
        // Register the Rust credential AEAD as the domain's preferred cipher
        // backend the moment the bridge exists; the domain falls back to its
        // built-in AES-GCM until then (and in its own unit tests).
        bindSecretCipherBackend(this::secretSeal, this::secretOpen)
    }

    actual fun runtimeIdentity(): String = UniffiBridgeCore.runtimeIdentity()

    actual fun initialize(sessionId: String, relayEndpoint: String?, capabilitiesJson: String) {
        RuntimeIdentityGate.initialize(
            provider = expectedRuntimeIdentityProvider,
            nativeIdentity = { runtimeIdentity() },
            initializeNative = {
                val next = NativeViewerSession.open(sessionId, relayEndpoint, capabilitiesJson)
                val previous = viewerSession
                viewerSession = next
                previous?.close()
            },
        )
    }

    actual fun connect() {
        requireViewerSession().connect()
    }

    actual fun disconnect() {
        val session = viewerSession ?: return
        viewerSession = null
        try {
            session.disconnect()
        } finally {
            session.close()
        }
    }

    actual fun startFramePump(callback: (RustVideoFrame) -> Unit) {
        requireViewerSession().startFramePump(
            object : FrameCallback {
                override fun onFrame(frame: uniffi.lumina_ffi.LuminaVideoFrame) {
                    callback(
                        RustVideoFrame(
                            width = frame.width.toInt(),
                            height = frame.height.toInt(),
                            timestampUs = frame.timestampUs.toLong(),
                            data = frame.data,
                            stride = frame.stride.toInt(),
                        ),
                    )
                }
            },
        )
    }

    actual fun startMetricsPump(callback: (RustStreamMetrics) -> Unit) {
        requireViewerSession().startMetricsPump(
            object : MetricsCallback {
                override fun onMetrics(metrics: uniffi.lumina_ffi.LuminaStreamMetrics) {
                    callback(metrics.toRustStreamMetrics())
                }
            },
        )
    }

    actual fun startControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (String, Long, Long) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit,
    ) {
        requireViewerSession().startControlPump(
            clipboardCallback = object : ClipboardCallback {
                override fun onClipboard(text: String) {
                    clipboardTextCallback(text)
                }

                override fun onClipboardImage(mimeType: String, data: ByteArray) {
                    clipboardImageCallback(mimeType, data)
                }
            },
            fileCallback = object : FileTransferCallback {
                override fun onProgress(transferId: String, bytesTransferred: ULong, totalBytes: ULong) {
                    fileProgressCallback(transferId, bytesTransferred.toLong(), totalBytes.toLong())
                }
            },
            collabCallback = object : CollabCallback {
                override fun onCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
                    collabCursorCallback(participantId, name, x, y, active)
                }

                override fun onParticipant(participantId: String, name: String, joined: Boolean) {
                    collabParticipantCallback(participantId, name, joined)
                }
            },
            audioCallback = object : AudioCallback {
                override fun onAudioFrame(
                    timestampUs: ULong,
                    sampleRate: UInt,
                    channels: UByte,
                    samples: ByteArray,
                ) {
                    audioCallback(timestampUs.toLong(), sampleRate.toInt(), channels.toInt(), samples)
                }
            },
            chatCallback = object : ChatCallback {
                override fun onChat(text: String, fromHost: Boolean, timestampUs: ULong) {
                    chatCallback(text, fromHost, timestampUs.toLong())
                }
            },
        )
    }

    actual fun sendCollabCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
        UniffiBridgeCore.sendCollabCursor(participantId, name, x, y, active)
    }

    actual fun setHostCredential(credential: String?) {
        UniffiBridgeCore.setHostCredential(credential)
    }

    actual fun setSessionCredential(credential: String?) {
        viewerSession?.setCredential(credential) ?: UniffiBridgeCore.setSessionCredential(credential)
    }

    actual fun startHost(bindAddr: String, certPath: String, fps: Int) {
        UniffiBridgeCore.startHost(bindAddr, certPath, fps)
    }

    actual fun stopHost() {
        UniffiBridgeCore.stopHost()
    }

    actual fun hostIsViewerConnected(): Boolean = UniffiBridgeCore.hostIsViewerConnected()

    actual fun hostCurtainEnabled(): Boolean = UniffiBridgeCore.hostCurtainEnabled()

    actual fun hostStreamConfig(): HostStreamRuntimeConfig = UniffiBridgeCore.hostStreamConfig()

    actual fun hostSendEncodedPacket(width: Int, height: Int, timestampUs: Long, keyframe: Boolean, payload: ByteArray) {
        UniffiBridgeCore.hostSendVideoPacket(
            uniffi.lumina_ffi.LuminaEncodedPacket(
                width = width.toUInt(),
                height = height.toUInt(),
                timestampUs = timestampUs.toULong(),
                keyframe = keyframe,
                payload = payload,
            ),
        )
    }

    actual fun hostSendAudio(samples: ByteArray) {
        UniffiBridgeCore.hostSendAudio(samples)
    }

    actual fun sendInput(serialized: String) {
        viewerSession?.sendInput(serialized) ?: UniffiBridgeCore.sendInput(serialized)
    }

    actual fun desktopCompanionRequest(actionJson: String): String =
        UniffiBridgeCore.companionRequest(actionJson)

    actual fun sendCurtain(enabled: Boolean) {
        UniffiBridgeCore.sendCurtain(enabled)
    }

    actual fun sendPowerAction(action: String) {
        UniffiBridgeCore.sendPowerAction(action)
    }

    actual fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String) {
        UniffiBridgeCore.sendStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
    }

    actual fun sendClipboard(text: String) {
        UniffiBridgeCore.sendClipboard(text)
    }

    actual fun sendClipboardPayload(text: String?, mimeType: String?, imageData: ByteArray?) {
        UniffiBridgeCore.sendClipboardPayload(text, mimeType, imageData)
    }

    actual fun sendWhiteboard(pathsJson: String) {
        UniffiBridgeCore.sendWhiteboard(pathsJson)
    }

    actual fun sendChat(text: String) {
        UniffiBridgeCore.sendChat(text)
    }

    actual fun captureScreenshot(): RustVideoFrame = UniffiBridgeCore.captureScreenshot()

    actual fun requestSwitchSides() {
        UniffiBridgeCore.requestSwitchSides()
    }

    actual fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?) {
        UniffiBridgeCore.sendSessionTransfer(transferId, fromDevice, toDevice, message)
    }

    actual fun startVpnTunnel(configJson: String) {
        UniffiBridgeCore.startVpnTunnel(configJson)
    }

    actual fun stopVpnTunnel() {
        UniffiBridgeCore.stopVpnTunnel()
    }

    actual fun setReverseScroll(enabled: Boolean) {
        UniffiBridgeCore.setReverseScroll(enabled)
    }

    actual fun tcpTunnelOpen(localPort: Int): String = UniffiBridgeCore.tcpTunnelOpen(localPort)

    actual fun tcpTunnelClose(tunnelId: String) {
        UniffiBridgeCore.tcpTunnelClose(tunnelId)
    }

    actual fun tcpTunnelList(): List<String> = UniffiBridgeCore.tcpTunnelList()

    actual fun secretSeal(key: ByteArray, plaintext: ByteArray): ByteArray = UniffiBridgeCore.secretSeal(key, plaintext)

    actual fun secretOpen(key: ByteArray, ciphertext: ByteArray): ByteArray = UniffiBridgeCore.secretOpen(key, ciphertext)

    actual fun setIncomingDirectory(path: String) {
        UniffiBridgeCore.setIncomingDirectory(path)
    }

    actual fun startFileTransfer(path: String, direction: String): String = UniffiBridgeCore.startFileTransfer(path, direction)

    actual fun startFileTransferTo(path: String, direction: String, remotePath: String?): String =
        UniffiBridgeCore.startFileTransferTo(path, direction, remotePath)

    actual fun fetchRemoteDirectory(path: String) = UniffiBridgeCore.fetchRemoteDirectory(path)

    actual fun requestRemoteFileDownload(path: String): String = UniffiBridgeCore.requestRemoteFileDownload(path)

    actual fun getDisplays(): List<RemoteDisplay> =
        viewerSession?.displays()?.map(UniffiBridgeCore::toRemoteDisplay) ?: UniffiBridgeCore.getDisplays()

    actual fun fetchDisplays(): List<RemoteDisplay> =
        viewerSession?.displays()?.map(UniffiBridgeCore::toRemoteDisplay) ?: UniffiBridgeCore.fetchDisplays()

    actual fun selectDisplay(index: Int) {
        UniffiBridgeCore.selectDisplay(index)
    }

    actual fun startAudio() {
        UniffiBridgeCore.startAudio()
    }

    actual fun stopAudio() {
        UniffiBridgeCore.stopAudio()
    }

    actual fun sendAudio(samples: ByteArray) {
        UniffiBridgeCore.sendAudio(samples)
    }

    private fun requireViewerSession(): NativeViewerSession =
        checkNotNull(viewerSession) { "Desktop QUIC viewer session is not initialized" }

    internal fun sendTextInputForDesktop(text: String) {
        viewerSession?.sendTextInput(text) ?: UniffiBridgeCore.sendTextInput(text)
    }

    actual fun serializeCapabilities(capability: Capability, hostAddress: String?, certPath: String?): String =
        serializer.capabilities(capability, hostAddress, certPath)

    actual fun serializeInput(event: InputEvent): String = serializer.input(event)

    actual fun certFingerprint(certPath: String): String = UniffiBridgeCore.certFingerprint(certPath)

    actual fun webrtcConnect(signalingUrl: String, sessionId: String, sessionToken: String?, certPath: String, stunUrl: String?) =
        RustEngineBridgeWebRtc.connect(signalingUrl, sessionId, sessionToken, certPath, stunUrl)

    actual fun webrtcConnectHost(signalingUrl: String, sessionId: String, sessionToken: String?, stunUrl: String?) =
        RustEngineBridgeWebRtc.connectHost(signalingUrl, sessionId, sessionToken, stunUrl)

    actual fun webrtcDisconnect() = RustEngineBridgeWebRtc.disconnect()

    actual fun webrtcIsConnected(): Boolean = RustEngineBridgeWebRtc.isConnected()

    actual fun webrtcSendInput(serialized: String) = RustEngineBridgeWebRtc.sendInput(serialized)

    actual fun startWebrtcFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) =
        RustEngineBridgeWebRtc.startFramePump(frameCallback, metricsCallback)

    actual fun startWebrtcControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (String, Long, Long) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit,
    ) = RustEngineBridgeWebRtc.startControlPump(
        clipboardTextCallback,
        clipboardImageCallback,
        fileProgressCallback,
        collabCursorCallback,
        collabParticipantCallback,
        audioCallback,
        chatCallback,
    )
}

actual fun RustEngineBridge.sendTextInput(text: String) {
    sendTextInputForDesktop(text)
}

private fun uniffi.lumina_ffi.LuminaStreamMetrics.toRustStreamMetrics() = RustStreamMetrics(
    latencyMs = latencyMs,
    fps = fps,
    bitrateKbps = bitrateKbps,
    packetLoss = packetLoss,
    jitterMs = jitterMs,
    deliveredFrames = deliveredFrames.toLong(),
    deliveredFps = deliveredFps,
    decodedFrames = decodedFrames.toLong(),
    decodedFps = decodedFps,
    presentedFrames = presentedFrames.toLong(),
    presentedFps = presentedFps,
    frameAgeMs = frameAgeMs,
    queueDepth = queueDepth.toInt(),
    queueCapacity = queueCapacity.toInt(),
    backpressureMs = backpressureMs,
    backpressureEvents = backpressureEvents.toLong(),
)
