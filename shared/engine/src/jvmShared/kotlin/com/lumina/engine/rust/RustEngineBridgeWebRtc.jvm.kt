package com.lumina.engine.rust

import com.lumina.engine.protocol.FileTransferProgress

/** WebRTC operations capture the caller bridge's explicit native owner. */
internal class RustEngineBridgeWebRtc(private val session: () -> NativeViewerSessionAdapter) {
    fun connect(signalingUrl: String, sessionId: String, sessionToken: String?, certPath: String, stunUrl: String?) =
        session().webrtcConnect(signalingUrl, sessionId, sessionToken, certPath, stunUrl)

    fun connectHost(signalingUrl: String, sessionId: String, sessionToken: String?, stunUrl: String?) =
        session().webrtcConnectHost(signalingUrl, sessionId, sessionToken, stunUrl)

    fun disconnect() = session().webrtcDisconnect()

    fun stopEncodedFramePump() = session().stopWebrtcPumps()

    fun isConnected(): Boolean = session().webrtcIsConnected()

    fun sendInput(serialized: String) = session().sendInput(serialized)

    fun startFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) =
        session().startWebrtcFramePump(frameCallback, metricsCallback)

    fun startControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit = { _, _, _ -> },
    ) {
        session().startWebrtcControlPump(
            clipboardTextCallback = clipboardTextCallback,
            clipboardImageCallback = clipboardImageCallback,
            fileProgressCallback = fileProgressCallback,
            collabCursorCallback = collabCursorCallback,
            collabParticipantCallback = collabParticipantCallback,
            audioCallback = audioCallback,
            chatCallback = chatCallback,
        )
    }
}
