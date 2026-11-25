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
actual class RustEngineBridge actual constructor(private val expectedRuntimeIdentityProvider: RuntimeIdentityProvider) :
    NativeViewerTransport,
    NativeWebRtcBridge,
    NativeHostBridge,
    NativeFileBridge,
    NativeTunnelBridge,
    NativeSecretCipher {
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

    actual override fun runtimeIdentity(): String = UniffiBridgeCore.runtimeIdentity()

    actual override fun initialize(sessionId: String, relayEndpoint: String?, capabilitiesJson: String) {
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

    actual override fun connect() {
        synchronized(sessionLock) { requireViewerSession() }.connect()
    }

    actual override fun connectedEndpoint(): String? = synchronized(sessionLock) { viewerSession?.connectedEndpoint() }

    actual override fun disconnect() {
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

    actual override fun startCursorPump(callback: (RustRemoteCursor) -> Unit) {
        requireViewerSession().startCursorPump(callback)
    }

    actual override fun startFramePump(callback: (RustVideoFrame) -> Unit) {
        val session = requireViewerSession()
        com.lumina.engine.decode.DesktopNativeFrames.enable(session.generation)
        session.startFramePump(callback)
    }

    actual override fun startMetricsPump(callback: (RustStreamMetrics) -> Unit) {
        requireViewerSession().startMetricsPump(callback)
    }

    actual override fun startControlPump(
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

    actual override fun sendCollabCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
        requireViewerSession().sendCollabCursor(participantId, name, x, y, active)
    }

    actual override fun configureHostVideo(codec: String, maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int) {
        UniffiBridgeCore.configureHostVideo(codec, maxWidth, maxHeight, bitrateKbps, maxFps)
    }

    actual override fun createHostInvitation(lifetimeSeconds: Int, permissions: List<String>): String =
        UniffiBridgeCore.createHostInvitation(lifetimeSeconds, permissions)
    actual override fun hostRelayAuthorization(sessionToken: String): String = UniffiBridgeCore.hostRelayAuthorization(sessionToken)
    actual override fun revokeHostInvitation() = UniffiBridgeCore.revokeHostInvitation()

    actual override fun setSessionCredential(credential: String?) {
        requireViewerSession().setCredential(credential)
    }

    actual override fun startHost(bindAddr: String, certPath: String, fps: Int) {
        UniffiBridgeCore.startHost(bindAddr, certPath, fps)
    }

    actual override fun stopHost() {
        UniffiBridgeCore.stopHost()
    }

    actual override fun hostTakeKeyframeRequest(): Boolean = UniffiBridgeCore.hostTakeKeyframeRequest()

    actual override fun hostIsViewerConnected(): Boolean = UniffiBridgeCore.hostIsViewerConnected()

    actual override fun hostStreamConfig(): HostStreamRuntimeConfig = UniffiBridgeCore.hostStreamConfig()

    actual override fun hostSendEncodedPacket(width: Int, height: Int, timestampUs: Long, keyframe: Boolean, payload: ByteArray) {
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

    actual override fun hostSendAudio(samples: ByteArray) {
        UniffiBridgeCore.hostSendAudio(samples)
    }

    actual override fun sendInput(serialized: String) {
        requireViewerSession().sendInput(serialized)
    }

    actual override fun desktopCompanionRequest(actionJson: String): String = requireViewerSession().desktopCompanionRequest(actionJson)

    actual override fun sendPowerAction(action: String) {
        requireViewerSession().sendPowerAction(action)
    }

    actual override fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String) {
        requireViewerSession().sendStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
    }

    actual override fun sendClipboard(text: String) {
        requireViewerSession().sendClipboard(text)
    }

    actual override fun sendClipboardPayload(text: String?, mimeType: String?, imageData: ByteArray?) {
        requireViewerSession().sendClipboardPayload(text, mimeType, imageData)
    }

    actual override fun sendChat(text: String) {
        requireViewerSession().sendChat(text)
    }

    actual override fun captureScreenshot(): RustVideoFrame = requireViewerSession().captureScreenshot()

    actual override fun requestSwitchSides() {
        requireViewerSession().requestSwitchSides()
    }

    actual override fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?) {
        requireViewerSession().sendSessionTransfer(transferId, fromDevice, toDevice, message)
    }

    actual override fun setReverseScroll(enabled: Boolean) {
        requireViewerSession().setReverseScroll(enabled)
    }

    actual override fun tcpTunnelOpen(localPort: Int): String = requireViewerSession().tcpTunnelOpen(localPort)

    actual override fun tcpTunnelClose(tunnelId: String) {
        requireViewerSession().tcpTunnelClose(tunnelId)
    }

    actual override fun tcpTunnelList(): List<String> = requireViewerSession().tcpTunnelList()

    actual override fun secretSeal(key: ByteArray, plaintext: ByteArray): ByteArray = UniffiBridgeCore.secretSeal(key, plaintext)

    actual override fun secretOpen(key: ByteArray, ciphertext: ByteArray): ByteArray = UniffiBridgeCore.secretOpen(key, ciphertext)

    actual override fun setIncomingDirectory(path: String) {
        UniffiBridgeCore.setIncomingDirectory(path)
    }

    actual override fun startFileTransfer(path: String, direction: String): String =
        requireViewerSession().startFileTransfer(path, direction, null)

    actual override fun startFileTransferTo(path: String, direction: String, remotePath: String?): String =
        requireViewerSession().startFileTransfer(path, direction, remotePath)

    actual override fun fetchRemoteDirectory(path: String) = requireViewerSession().fetchRemoteDirectory(path)

    actual override fun requestRemoteFileDownload(path: String): String = requireViewerSession().requestRemoteFileDownload(path)

    actual override fun requestRemoteFolderDownload(path: String, cacheDirectory: String): String =
        requireViewerSession().requestRemoteFolderDownload(path, cacheDirectory)

    actual override fun uploadFolder(path: String, destination: String): String = requireViewerSession().uploadFolder(path, destination)

    actual override fun fileTransfers(): List<FileTransferProgress> = requireViewerSession().fileTransfers()

    actual override fun cancelFileTransfer(transferId: String) = requireViewerSession().cancelFileTransfer(transferId)

    actual override fun getDisplays(): List<RemoteDisplay> = requireViewerSession().displays()

    actual override fun fetchDisplays(): List<RemoteDisplay> = requireViewerSession().fetchDisplays()

    actual override fun selectDisplay(index: Int) {
        requireViewerSession().selectDisplay(index)
    }

    actual override fun selectDisplayConfirmed(index: Int, name: String): Long = requireViewerSession().selectDisplayConfirmed(index, name)

    actual override fun startAudio() {
        requireViewerSession().startAudio()
    }

    actual override fun stopAudio() {
        requireViewerSession().stopAudio()
    }

    actual override fun sendAudio(samples: ByteArray) {
        requireViewerSession().sendAudio(samples)
    }

    private fun requireViewerSession(): NativeViewerSessionAdapter = synchronized(sessionLock) {
        checkNotNull(viewerSession) { "Native viewer session is not initialized or has ended" }
    }

    internal fun sendTextInputForDesktop(text: String) {
        requireViewerSession().sendTextInput(text)
    }

    actual override fun serializeCapabilities(capability: Capability, hostAddress: String?, certPath: String?): String =
        serializer.capabilities(capability, hostAddress, certPath)

    actual override fun serializeInput(event: InputEvent): String = serializer.input(event)

    actual override fun certFingerprint(certPath: String): String = UniffiBridgeCore.certFingerprint(certPath)

    actual override fun webrtcConnect(signalingUrl: String, sessionId: String, sessionToken: String?, certPath: String, stunUrl: String?) =
        webRtc.connect(signalingUrl, sessionId, sessionToken, certPath, stunUrl)

    actual override fun webrtcConnectHost(signalingUrl: String, sessionId: String, sessionToken: String?, stunUrl: String?) =
        webRtc.connectHost(signalingUrl, sessionId, sessionToken, stunUrl)

    actual override fun webrtcDisconnect() = webRtc.disconnect()

    actual override fun webrtcIsConnected(): Boolean = webRtc.isConnected()

    actual override fun webrtcSendInput(serialized: String) = webRtc.sendInput(serialized)

    actual override fun startWebrtcFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) =
        webRtc.startFramePump(frameCallback, metricsCallback)

    actual override fun startWebrtcControlPump(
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
