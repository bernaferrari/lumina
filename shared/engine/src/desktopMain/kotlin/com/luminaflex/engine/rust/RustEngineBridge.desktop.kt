package com.luminaflex.engine.rust

import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.engine.host.HostStreamRuntimeConfig
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.runtime.RuntimeIdentityGate
import com.luminaflex.engine.runtime.RuntimeIdentityProvider
import com.luminaflex.engine.security.bindSecretCipherBackend
import org.koin.core.annotation.Singleton
import uniffi.lumina_ffi.FrameCallback

@Singleton
actual class RustEngineBridge actual constructor(
    private val expectedRuntimeIdentityProvider: RuntimeIdentityProvider,
) {
    private val serializer = RustBridgeSerializer()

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
                UniffiBridgeCore.initialize(sessionId, relayEndpoint, capabilitiesJson)
            },
        )
    }

    actual fun connect() {
        UniffiBridgeCore.connect()
    }

    actual fun disconnect() {
        UniffiBridgeCore.disconnect()
    }

    actual fun startFramePump(callback: (RustVideoFrame) -> Unit) {
        uniffi.lumina_ffi.startFramePump(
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
    UniffiBridgeCore.sendTextInput(text)
}
