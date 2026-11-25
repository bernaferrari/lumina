package com.lumina.engine.rust

import com.lumina.domain.model.Capability
import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.host.HostStreamRuntimeConfig
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.RemoteDirectoryListing

/**
 * Viewer session lifecycle, media/control pumps, display selection, input,
 * clipboard, collaboration, audio, companion RPC, and wire serialization.
 */
interface NativeViewerTransport {
    /** Serialized native identity; validate it before any ABI-dependent call. */
    fun runtimeIdentity(): String

    fun initialize(sessionId: String, relayEndpoint: String?, capabilitiesJson: String)

    fun connect()

    fun connectedEndpoint(): String?

    fun disconnect()

    fun setSessionCredential(credential: String?)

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

    fun sendInput(serialized: String)

    /** Direct-QUIC desktop companion request. Returns the wire response JSON. */
    fun desktopCompanionRequest(actionJson: String): String

    fun sendPowerAction(action: String)

    fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String)

    fun sendClipboard(text: String)

    fun sendClipboardPayload(text: String?, mimeType: String?, imageData: ByteArray?)

    fun sendCollabCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean)

    fun sendChat(text: String)

    fun captureScreenshot(): RustVideoFrame

    fun requestSwitchSides()

    fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?)

    fun setReverseScroll(enabled: Boolean)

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
}

/** WebRTC relay transport operations bound to an explicit native viewer session. */
interface NativeWebRtcBridge {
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
}

/** Embedded QUIC host lifecycle, invitation grants, and outbound media. */
interface NativeHostBridge {
    fun startHost(bindAddr: String, certPath: String, fps: Int)

    fun stopHost()

    fun configureHostVideo(codec: String, maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int)

    fun createHostInvitation(lifetimeSeconds: Int, permissions: List<String>): String

    fun hostRelayAuthorization(sessionToken: String): String

    fun revokeHostInvitation()

    fun hostTakeKeyframeRequest(): Boolean

    fun hostIsViewerConnected(): Boolean

    fun hostStreamConfig(): HostStreamRuntimeConfig

    fun hostSendEncodedPacket(width: Int, height: Int, timestampUs: Long, keyframe: Boolean, payload: ByteArray)

    fun hostSendAudio(samples: ByteArray)
}

/** Remote directory browsing and file/folder transfers over the native session. */
interface NativeFileBridge {
    fun setIncomingDirectory(path: String)

    fun startFileTransfer(path: String, direction: String): String

    fun startFileTransferTo(path: String, direction: String, remotePath: String?): String

    fun fetchRemoteDirectory(path: String): RemoteDirectoryListing

    fun requestRemoteFileDownload(path: String): String

    fun requestRemoteFolderDownload(path: String, cacheDirectory: String): String

    fun uploadFolder(path: String, destination: String): String

    fun fileTransfers(): List<FileTransferProgress>

    fun cancelFileTransfer(transferId: String)
}

/** Viewer-side SOCKS5 TCP tunnels bound to the native session. */
interface NativeTunnelBridge {
    fun tcpTunnelOpen(localPort: Int): String

    fun tcpTunnelClose(tunnelId: String)

    fun tcpTunnelList(): List<String>
}

/** Native credential AEAD seal/open seam backed by Rust cryptography. */
interface NativeSecretCipher {
    fun secretSeal(key: ByteArray, plaintext: ByteArray): ByteArray

    fun secretOpen(key: ByteArray, ciphertext: ByteArray): ByteArray
}
