package com.luminaflex.engine.rust

import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.engine.decode.EncodedVideoPacket
import com.luminaflex.engine.decode.PlatformVideoDecoder
import com.luminaflex.engine.decode.createPlatformVideoDecoder
import com.luminaflex.engine.host.HostStreamRuntimeConfig
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.runtime.RuntimeIdentityGate
import com.luminaflex.engine.runtime.RuntimeIdentityProvider
import com.luminaflex.engine.security.bindSecretCipherBackend
import org.koin.core.annotation.Singleton
import uniffi.lumina_ffi.EncodedPacketCallback

@Singleton
actual class RustEngineBridge actual constructor(
    private val expectedRuntimeIdentityProvider: RuntimeIdentityProvider,
) {
    private val serializer = RustBridgeSerializer()
    private var decoder: PlatformVideoDecoder? = null
    private var videoCodec = VideoCodec.AV1

    private fun videoDecoder(): PlatformVideoDecoder =
        decoder ?: createPlatformVideoDecoder(videoCodec).also { decoder = it }

    init {
        System.setProperty("jna.nounpack", "true")
        System.loadLibrary("lumina_ffi")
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
                UniffiBridgeCore.initialize(sessionId, relayEndpoint, capabilitiesJson)
            },
        )
        decoder?.release()
        decoder = null
        videoCodec = parseVideoCodec(capabilitiesJson)
    }

    actual fun connect() {
        UniffiBridgeCore.connect()
    }

    actual fun disconnect() {
        decoder?.release()
        decoder = null
        UniffiBridgeCore.disconnect()
    }

    actual fun startFramePump(callback: (RustVideoFrame) -> Unit) {
        uniffi.lumina_ffi.startEncodedFramePump(
            object : EncodedPacketCallback {
                override fun onPacket(packet: uniffi.lumina_ffi.LuminaEncodedPacket) {
                    videoDecoder().decode(packet.toEncodedVideoPacket())?.let(callback)
                }
            },
        )
    }

    actual fun startMetricsPump(callback: (RustStreamMetrics) -> Unit) {
        UniffiBridgeCore.startMetricsPump(callback)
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
        UniffiBridgeCore.startControlPump(
            clipboardTextCallback,
            clipboardImageCallback,
            fileProgressCallback,
            collabCursorCallback,
            collabParticipantCallback,
            audioCallback,
            chatCallback,
        )
    }

    actual fun sendCollabCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
        UniffiBridgeCore.sendCollabCursor(participantId, name, x, y, active)
    }

    actual fun setHostCredential(credential: String?) {
        UniffiBridgeCore.setHostCredential(credential)
    }

    actual fun setSessionCredential(credential: String?) {
        UniffiBridgeCore.setSessionCredential(credential)
    }

    actual fun startHost(bindAddr: String, certPath: String, fps: Int) {
        UniffiBridgeCore.setHostInputCallback(
            com.luminaflex.engine.host
                .AndroidHostInputCallback(),
        )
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
        UniffiBridgeCore.sendInput(serialized)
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

    actual fun getDisplays(): List<RemoteDisplay> = UniffiBridgeCore.getDisplays()

    actual fun fetchDisplays(): List<RemoteDisplay> = UniffiBridgeCore.fetchDisplays()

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

    actual fun startWebrtcFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) {
        uniffi.lumina_ffi.webrtcStartEncodedFramePump(
            object : EncodedPacketCallback {
                override fun onPacket(packet: uniffi.lumina_ffi.LuminaEncodedPacket) {
                    videoDecoder().decode(packet.toEncodedVideoPacket())?.let(frameCallback)
                }
            },
            object : uniffi.lumina_ffi.MetricsCallback {
                override fun onMetrics(metrics: uniffi.lumina_ffi.LuminaStreamMetrics) {
                    metricsCallback(
                        RustStreamMetrics(
                            latencyMs = metrics.latencyMs,
                            fps = metrics.fps,
                            bitrateKbps = metrics.bitrateKbps,
                            packetLoss = metrics.packetLoss,
                            jitterMs = metrics.jitterMs,
                            deliveredFrames = metrics.deliveredFrames.toLong(),
                            deliveredFps = metrics.deliveredFps,
                            decodedFrames = metrics.decodedFrames.toLong(),
                            decodedFps = metrics.decodedFps,
                            presentedFrames = metrics.presentedFrames.toLong(),
                            presentedFps = metrics.presentedFps,
                            frameAgeMs = metrics.frameAgeMs,
                            queueDepth = metrics.queueDepth.toInt(),
                            queueCapacity = metrics.queueCapacity.toInt(),
                            backpressureMs = metrics.backpressureMs,
                            backpressureEvents = metrics.backpressureEvents.toLong(),
                        ),
                    )
                }
            },
        )
    }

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
    UniffiBridgeCore.sendTextInput(text)
}

private fun uniffi.lumina_ffi.LuminaEncodedPacket.toEncodedVideoPacket(): EncodedVideoPacket = EncodedVideoPacket(
    width = width.toInt(),
    height = height.toInt(),
    timestampUs = timestampUs.toLong(),
    keyframe = keyframe,
    payload = payload,
)

private fun parseVideoCodec(capabilitiesJson: String): VideoCodec {
    val match =
        Regex(""""video_codec"\s*:\s*"([A-Z0-9_]+)"""").find(capabilitiesJson)
            ?: return VideoCodec.AV1
    return runCatching { VideoCodec.valueOf(match.groupValues[1]) }.getOrDefault(VideoCodec.AV1)
}
