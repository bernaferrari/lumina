package com.lumina.engine.rust

import com.lumina.domain.model.Capability
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.decode.EncodedVideoPacket
import com.lumina.engine.decode.PlatformVideoDecoder
import com.lumina.engine.decode.createPlatformVideoDecoder
import com.lumina.engine.host.HostStreamRuntimeConfig
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.runtime.RuntimeIdentityGate
import com.lumina.engine.runtime.RuntimeIdentityProvider
import com.lumina.engine.security.bindSecretCipherBackend
import org.koin.core.annotation.Singleton
import uniffi.lumina_ffi.EncodedPacketCallback

@Singleton
actual class RustEngineBridge actual constructor(private val expectedRuntimeIdentityProvider: RuntimeIdentityProvider) {
    actual fun newViewerBridge(): RustEngineBridge = RustEngineBridge(expectedRuntimeIdentityProvider)

    private val serializer = RustBridgeSerializer()

    /** Guards decoder creation/release against races with pump callbacks and disconnect. */
    private val decoderLock = Any()

    @Volatile
    private var decoder: PlatformVideoDecoder? = null

    @Volatile
    private var videoCodec = VideoCodec.AV1

    /**
     * Set while no native session owns the decoder: pump packets observed after a release are
     * dropped instead of recreating a decoder for a dead session. The lock is held only for
     * get/release, never for decode itself.
     */
    @Volatile
    private var decoderReleased = true

    private fun videoDecoder(): PlatformVideoDecoder? = synchronized(decoderLock) {
        if (decoderReleased) {
            null
        } else {
            decoder ?: createPlatformVideoDecoder(videoCodec).also { decoder = it }
        }
    }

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
        synchronized(decoderLock) {
            decoder?.release()
            decoder = null
            // A fresh native session invalidates any decoder left over from the
            // previous one (released above) and re-arms packet admission for the
            // new session, whose packets only flow after connect + pump setup.
            videoCodec = parseVideoCodec(capabilitiesJson)
            decoderReleased = false
        }
    }

    actual fun connect() {
        UniffiBridgeCore.connect()
        synchronized(decoderLock) {
            val selected = UniffiBridgeCore.negotiatedVideoCodec()
            if (selected != null) {
                decoder?.release()
                decoder = null
                videoCodec = VideoCodec.valueOf(selected)
            }
        }
    }

    actual fun disconnect() {
        // Stop the native encoded-frame pump before touching the decoder so a
        // late packet callback cannot resurrect (or decode into) a decoder for
        // a session that is going away. No-op when no WebRTC pump is running.
        RustEngineBridgeWebRtc.stopEncodedFramePump()
        // Deny new packet admission first, then release and drop the decoder,
        // all under the lock so a racing onPacket can neither recreate nor use
        // a released decoder.
        synchronized(decoderLock) {
            decoderReleased = true
            decoder?.release()
            decoder = null
        }
        UniffiBridgeCore.disconnect()
    }

    actual fun startCursorPump(callback: (RustRemoteCursor) -> Unit) {
        UniffiBridgeCore.startCursorPump(callback)
    }

    actual fun startFramePump(callback: (RustVideoFrame) -> Unit) {
        uniffi.lumina_ffi.startEncodedFramePump(
            object : EncodedPacketCallback {
                override fun onPacket(packet: uniffi.lumina_ffi.LuminaEncodedPacket) {
                    val decoder = videoDecoder() ?: return
                    decoder.decode(packet.toEncodedVideoPacket())?.let(callback)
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
            com.lumina.engine.host
                .AndroidHostInputCallback(),
        )
        UniffiBridgeCore.startHost(bindAddr, certPath, fps)
    }

    actual fun stopHost() {
        UniffiBridgeCore.stopHost()
    }

    actual fun hostIsViewerConnected(): Boolean = UniffiBridgeCore.hostIsViewerConnected()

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

    actual fun connectedEndpoint(): String? = UniffiBridgeCore.connectedEndpoint()

    actual fun desktopCompanionRequest(actionJson: String): String = UniffiBridgeCore.companionRequest(actionJson)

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
                    val decoder = videoDecoder() ?: return
                    decoder.decode(packet.toEncodedVideoPacket())?.let(frameCallback)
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
                            desktopIdleHealthy = metrics.desktopIdleHealthy,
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
