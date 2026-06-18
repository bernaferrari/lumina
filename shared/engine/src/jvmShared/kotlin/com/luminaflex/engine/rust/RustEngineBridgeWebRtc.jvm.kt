package com.luminaflex.engine.rust

/** Shared JVM WebRTC FFI delegation for desktop and Android. */
internal object RustEngineBridgeWebRtc {
    fun connect(
        signalingUrl: String,
        sessionId: String,
        sessionToken: String?,
        certPath: String,
        stunUrl: String?,
    ) {
        UniffiBridgeCore.webrtcConnect(signalingUrl, sessionId, sessionToken, certPath, stunUrl)
    }

    fun connectHost(
        signalingUrl: String,
        sessionId: String,
        sessionToken: String?,
        stunUrl: String?,
    ) {
        UniffiBridgeCore.webrtcConnectHost(signalingUrl, sessionId, sessionToken, stunUrl)
    }

    fun disconnect() {
        UniffiBridgeCore.webrtcDisconnect()
    }

    fun isConnected(): Boolean = UniffiBridgeCore.webrtcIsConnected()

    fun sendInput(serialized: String) {
        UniffiBridgeCore.webrtcSendInput(serialized)
    }

    fun startFramePump(
        frameCallback: (RustVideoFrame) -> Unit,
        metricsCallback: (RustStreamMetrics) -> Unit,
    ) {
        UniffiBridgeCore.startWebrtcFramePump(frameCallback, metricsCallback)
    }

    fun startControlPump(
        clipboardCallback: (String) -> Unit,
        fileProgressCallback: (String, Long, Long) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
    ) {
        UniffiBridgeCore.startWebrtcControlPump(
            clipboardCallback = clipboardCallback,
            fileProgressCallback = fileProgressCallback,
            collabCursorCallback = collabCursorCallback,
            collabParticipantCallback = collabParticipantCallback,
            audioCallback = audioCallback,
        )
    }
}