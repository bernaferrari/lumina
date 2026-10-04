package com.lumina.engine.rust

import com.lumina.domain.model.Capability
import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.host.HostStreamRuntimeConfig
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.runtime.RuntimeIdentityGate
import com.lumina.engine.runtime.RuntimeIdentityProvider
import com.lumina.engine.security.bindSecretCipherBackend
import org.koin.core.annotation.Singleton

@Singleton
actual class RustEngineBridge actual constructor(private val expectedRuntimeIdentityProvider: RuntimeIdentityProvider) {
    private val serializer = RustBridgeSerializer()

    actual fun newViewerBridge(): RustEngineBridge = RustEngineBridge(expectedRuntimeIdentityProvider)

    /**
     * Desktop QUIC owns a native session handle for its entire initialized
     * lifetime. The legacy free-function facade remains available below only
     * for shared methods that are also used by WebRTC before a QUIC handle
     * exists.
     */
    @Volatile
    private var viewerSession: NativeViewerSessionAdapter? = null
    private var hasOwnedViewer = false

    /** Serializes viewer-session swaps so commands never observe a half-swapped handle. */
    private val sessionLock = Any()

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
                // Detach the stale handle BEFORE opening the replacement, so no
                // command can route to the outgoing session while its successor
                // is being constructed; the new handle is swapped in only once
                // fully opened.
                val previous = synchronized(sessionLock) {
                    hasOwnedViewer = true
                    val old = viewerSession
                    viewerSession = null
                    old
                }
                val next = NativeViewerSessionAdapter.open(sessionId, relayEndpoint, capabilitiesJson)
                synchronized(sessionLock) {
                    viewerSession = next
                }
                previous?.close()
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
        fileProgressCallback: (String, Long, Long) -> Unit,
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
        viewerSessionOrFacade()?.sendCollabCursor(participantId, name, x, y, active)
            ?: UniffiBridgeCore.sendCollabCursor(participantId, name, x, y, active)
    }

    actual fun setHostCredential(credential: String?) {
        UniffiBridgeCore.setHostCredential(credential)
    }

    actual fun setSessionCredential(credential: String?) {
        viewerSessionOrFacade()?.setCredential(credential) ?: UniffiBridgeCore.setSessionCredential(credential)
    }

    actual fun startHost(bindAddr: String, certPath: String, fps: Int) {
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
        viewerSessionOrFacade()?.sendInput(serialized) ?: UniffiBridgeCore.sendInput(serialized)
    }

    actual fun desktopCompanionRequest(actionJson: String): String =
        viewerSessionOrFacade()?.desktopCompanionRequest(actionJson) ?: UniffiBridgeCore.companionRequest(actionJson)

    actual fun sendPowerAction(action: String) {
        viewerSessionOrFacade()?.sendPowerAction(action) ?: UniffiBridgeCore.sendPowerAction(action)
    }

    actual fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String) {
        viewerSessionOrFacade()?.sendStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
            ?: UniffiBridgeCore.sendStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
    }

    actual fun sendClipboard(text: String) {
        viewerSessionOrFacade()?.sendClipboard(text) ?: UniffiBridgeCore.sendClipboard(text)
    }

    actual fun sendClipboardPayload(text: String?, mimeType: String?, imageData: ByteArray?) {
        viewerSessionOrFacade()?.sendClipboardPayload(text, mimeType, imageData)
            ?: UniffiBridgeCore.sendClipboardPayload(text, mimeType, imageData)
    }

    actual fun sendWhiteboard(pathsJson: String) {
        UniffiBridgeCore.sendWhiteboard(pathsJson)
    }

    actual fun sendChat(text: String) {
        UniffiBridgeCore.sendChat(text)
    }

    actual fun captureScreenshot(): RustVideoFrame = requireViewerSession().captureScreenshot()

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
        viewerSessionOrFacade()?.setReverseScroll(enabled) ?: UniffiBridgeCore.setReverseScroll(enabled)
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

    actual fun startFileTransfer(path: String, direction: String): String =
        viewerSessionOrFacade()?.startFileTransfer(path, direction, null) ?: UniffiBridgeCore.startFileTransfer(path, direction)

    actual fun startFileTransferTo(path: String, direction: String, remotePath: String?): String =
        viewerSessionOrFacade()?.startFileTransfer(path, direction, remotePath)
            ?: UniffiBridgeCore.startFileTransferTo(path, direction, remotePath)

    actual fun fetchRemoteDirectory(path: String) =
        viewerSessionOrFacade()?.fetchRemoteDirectory(path) ?: UniffiBridgeCore.fetchRemoteDirectory(path)

    actual fun requestRemoteFileDownload(path: String): String =
        viewerSessionOrFacade()?.requestRemoteFileDownload(path) ?: UniffiBridgeCore.requestRemoteFileDownload(path)

    actual fun getDisplays(): List<RemoteDisplay> = viewerSessionOrFacade()?.displays() ?: UniffiBridgeCore.getDisplays()

    actual fun fetchDisplays(): List<RemoteDisplay> = viewerSessionOrFacade()?.displays() ?: UniffiBridgeCore.fetchDisplays()

    actual fun selectDisplay(index: Int) {
        viewerSessionOrFacade()?.selectDisplay(index) ?: UniffiBridgeCore.selectDisplay(index)
    }

    actual fun startAudio() {
        viewerSessionOrFacade()?.startAudio() ?: UniffiBridgeCore.startAudio()
    }

    actual fun stopAudio() {
        viewerSessionOrFacade()?.stopAudio() ?: UniffiBridgeCore.stopAudio()
    }

    actual fun sendAudio(samples: ByteArray) {
        viewerSessionOrFacade()?.sendAudio(samples) ?: UniffiBridgeCore.sendAudio(samples)
    }

    private fun requireViewerSession(): NativeViewerSessionAdapter =
        checkNotNull(viewerSession) { "Desktop QUIC viewer session is not initialized" }

    /** A retired native viewer must never send through another viewer's application facade. */
    private fun viewerSessionOrFacade(): NativeViewerSessionAdapter? = synchronized(sessionLock) {
        check(!hasOwnedViewer || viewerSession != null) { "Desktop native viewer session has ended" }
        viewerSession
    }

    internal fun sendTextInputForDesktop(text: String) {
        viewerSessionOrFacade()?.sendTextInput(text) ?: UniffiBridgeCore.sendTextInput(text)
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
