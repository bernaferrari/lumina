package com.lumina.engine.rust

import com.lumina.domain.model.Capability
import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.host.HostStreamRuntimeConfig
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.runtime.RuntimeIdentityGate
import com.lumina.engine.runtime.RuntimeIdentityProvider
import com.lumina.engine.security.bindSecretCipherBackend
import org.koin.core.annotation.Singleton

@Singleton
actual class RustEngineBridge actual constructor(private val expectedRuntimeIdentityProvider: RuntimeIdentityProvider) {
    private val serializer = RustBridgeSerializer()

    actual fun newViewerBridge(): RustEngineBridge = RustEngineBridge(expectedRuntimeIdentityProvider)

    /** QUIC, MoQ and WebRTC each retain one explicit native viewer handle. */
    @Volatile
    private var viewerSession: NativeViewerSessionAdapter? = null

    /** Serializes viewer-session swaps so commands never observe a half-swapped handle. */
    private val sessionLock = Any()
    private val webRtc = RustEngineBridgeWebRtc(::requireViewerSession)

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
                synchronized(sessionLock) {
                    val previous = viewerSession
                    viewerSession = null
                    try {
                        viewerSession = NativeViewerSessionAdapter.open(sessionId, relayEndpoint, capabilitiesJson)
                    } finally {
                        previous?.close()
                    }
                }
            },
        )
    }

    actual fun connect() {
        synchronized(sessionLock) { requireViewerSession() }.connect()
    }

    actual fun connectedEndpoint(): String? = synchronized(sessionLock) { viewerSession?.connectedEndpoint() }

    actual fun disconnect() {
        val session = synchronized(sessionLock) {
            val current = viewerSession ?: return
            viewerSession = null
            current
        }
        try {
            session.disconnect()
        } finally {
            session.close()
        }
    }

    actual fun startCursorPump(callback: (RustRemoteCursor) -> Unit) {
        requireViewerSession().startCursorPump(callback)
    }

    actual fun startFramePump(callback: (RustVideoFrame) -> Unit) {
        val session = requireViewerSession()
        com.lumina.engine.decode.DesktopNativeFrames.enable(session.generation)
        session.startFramePump(callback)
    }

    actual fun startMetricsPump(callback: (RustStreamMetrics) -> Unit) {
        requireViewerSession().startMetricsPump(callback)
    }

    actual fun startControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit,
    ) {
        requireViewerSession().startControlPump(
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
        requireViewerSession().sendCollabCursor(participantId, name, x, y, active)
    }

    actual fun configureHostVideo(codec: String, maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int) {
        UniffiBridgeCore.configureHostVideo(codec, maxWidth, maxHeight, bitrateKbps, maxFps)
    }

    actual fun createHostInvitation(lifetimeSeconds: Int, permissions: List<String>): String =
        UniffiBridgeCore.createHostInvitation(lifetimeSeconds, permissions)
    actual fun hostRelayAuthorization(sessionToken: String): String = UniffiBridgeCore.hostRelayAuthorization(sessionToken)
    actual fun revokeHostInvitation() = UniffiBridgeCore.revokeHostInvitation()

    actual fun setSessionCredential(credential: String?) {
        requireViewerSession().setCredential(credential)
    }

    actual fun startHost(bindAddr: String, certPath: String, fps: Int) {
        UniffiBridgeCore.startHost(bindAddr, certPath, fps)
    }

    actual fun stopHost() {
        UniffiBridgeCore.stopHost()
    }

    actual fun hostTakeKeyframeRequest(): Boolean = UniffiBridgeCore.hostTakeKeyframeRequest()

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
        requireViewerSession().sendInput(serialized)
    }

    actual fun desktopCompanionRequest(actionJson: String): String = requireViewerSession().desktopCompanionRequest(actionJson)

    actual fun sendPowerAction(action: String) {
        requireViewerSession().sendPowerAction(action)
    }

    actual fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String) {
        requireViewerSession().sendStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
    }

    actual fun sendClipboard(text: String) {
        requireViewerSession().sendClipboard(text)
    }

    actual fun sendClipboardPayload(text: String?, mimeType: String?, imageData: ByteArray?) {
        requireViewerSession().sendClipboardPayload(text, mimeType, imageData)
    }

    actual fun sendWhiteboard(pathsJson: String) {
        requireViewerSession().sendWhiteboard(pathsJson)
    }

    actual fun sendChat(text: String) {
        requireViewerSession().sendChat(text)
    }

    actual fun captureScreenshot(): RustVideoFrame = requireViewerSession().captureScreenshot()

    actual fun requestSwitchSides() {
        requireViewerSession().requestSwitchSides()
    }

    actual fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?) {
        requireViewerSession().sendSessionTransfer(transferId, fromDevice, toDevice, message)
    }

    actual fun startVpnTunnel(configJson: String) {
        requireViewerSession().startVpnTunnel(configJson)
    }

    actual fun stopVpnTunnel() {
        requireViewerSession().stopVpnTunnel()
    }

    actual fun setReverseScroll(enabled: Boolean) {
        requireViewerSession().setReverseScroll(enabled)
    }

    actual fun tcpTunnelOpen(localPort: Int): String = requireViewerSession().tcpTunnelOpen(localPort)

    actual fun tcpTunnelClose(tunnelId: String) {
        requireViewerSession().tcpTunnelClose(tunnelId)
    }

    actual fun tcpTunnelList(): List<String> = requireViewerSession().tcpTunnelList()

    actual fun secretSeal(key: ByteArray, plaintext: ByteArray): ByteArray = UniffiBridgeCore.secretSeal(key, plaintext)

    actual fun secretOpen(key: ByteArray, ciphertext: ByteArray): ByteArray = UniffiBridgeCore.secretOpen(key, ciphertext)

    actual fun setIncomingDirectory(path: String) {
        UniffiBridgeCore.setIncomingDirectory(path)
    }

    actual fun startFileTransfer(path: String, direction: String): String = requireViewerSession().startFileTransfer(path, direction, null)

    actual fun startFileTransferTo(path: String, direction: String, remotePath: String?): String =
        requireViewerSession().startFileTransfer(path, direction, remotePath)

    actual fun fetchRemoteDirectory(path: String) = requireViewerSession().fetchRemoteDirectory(path)

    actual fun requestRemoteFileDownload(path: String): String = requireViewerSession().requestRemoteFileDownload(path)

    actual fun requestRemoteFolderDownload(path: String, cacheDirectory: String): String =
        requireViewerSession().requestRemoteFolderDownload(path, cacheDirectory)

    actual fun uploadFolder(path: String, destination: String): String = requireViewerSession().uploadFolder(path, destination)

    actual fun fileTransfers(): List<FileTransferProgress> = requireViewerSession().fileTransfers()

    actual fun cancelFileTransfer(transferId: String) = requireViewerSession().cancelFileTransfer(transferId)

    actual fun getDisplays(): List<RemoteDisplay> = requireViewerSession().displays()

    actual fun fetchDisplays(): List<RemoteDisplay> = requireViewerSession().fetchDisplays()

    actual fun selectDisplay(index: Int) {
        requireViewerSession().selectDisplay(index)
    }

    actual fun selectDisplayConfirmed(index: Int, name: String): Long = requireViewerSession().selectDisplayConfirmed(index, name)

    actual fun startAudio() {
        requireViewerSession().startAudio()
    }

    actual fun stopAudio() {
        requireViewerSession().stopAudio()
    }

    actual fun sendAudio(samples: ByteArray) {
        requireViewerSession().sendAudio(samples)
    }

    private fun requireViewerSession(): NativeViewerSessionAdapter = synchronized(sessionLock) {
        checkNotNull(viewerSession) { "Native viewer session is not initialized or has ended" }
    }

    internal fun sendTextInputForDesktop(text: String) {
        requireViewerSession().sendTextInput(text)
    }

    actual fun serializeCapabilities(capability: Capability, hostAddress: String?, certPath: String?): String =
        serializer.capabilities(capability, hostAddress, certPath)

    actual fun serializeInput(event: InputEvent): String = serializer.input(event)

    actual fun certFingerprint(certPath: String): String = UniffiBridgeCore.certFingerprint(certPath)

    actual fun webrtcConnect(signalingUrl: String, sessionId: String, sessionToken: String?, certPath: String, stunUrl: String?) =
        webRtc.connect(signalingUrl, sessionId, sessionToken, certPath, stunUrl)

    actual fun webrtcConnectHost(signalingUrl: String, sessionId: String, sessionToken: String?, stunUrl: String?) =
        webRtc.connectHost(signalingUrl, sessionId, sessionToken, stunUrl)

    actual fun webrtcDisconnect() = webRtc.disconnect()

    actual fun webrtcIsConnected(): Boolean = webRtc.isConnected()

    actual fun webrtcSendInput(serialized: String) = webRtc.sendInput(serialized)

    actual fun startWebrtcFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) =
        webRtc.startFramePump(frameCallback, metricsCallback)

    actual fun startWebrtcControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit,
    ) = webRtc.startControlPump(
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
