package com.lumina.engine.rust

/** Shared JVM WebRTC FFI delegation for desktop and Android. */
internal object RustEngineBridgeWebRtc {
    /**
     * Session id of the most recent WebRTC connect. The native stop-pump
     * functions address a session by the id passed to [connect]/[connectHost],
     * so it is retained until teardown completes.
     */
    @Volatile
    private var sessionId: String? = null

    fun connect(signalingUrl: String, sessionId: String, sessionToken: String?, certPath: String, stunUrl: String?) {
        this.sessionId = sessionId
        UniffiBridgeCore.webrtcConnect(signalingUrl, sessionId, sessionToken, certPath, stunUrl)
    }

    fun connectHost(signalingUrl: String, sessionId: String, sessionToken: String?, stunUrl: String?) {
        this.sessionId = sessionId
        UniffiBridgeCore.webrtcConnectHost(signalingUrl, sessionId, sessionToken, stunUrl)
    }

    fun disconnect() {
        // Stop the native pumps before tearing down the transport so in-flight
        // callbacks cannot fire into a session that is going away. Each stop is
        // independently guarded (and idempotent by Rust design) so one failure
        // cannot skip the rest of the teardown.
        val id = sessionId
        if (id != null) {
            runCatching { UniffiBridgeCore.webrtcStopEncodedFramePump(id) }
                .onFailure { println("WARN [RustEngineBridgeWebRtc] webrtcStopEncodedFramePump failed during disconnect: ${it.message}") }
            runCatching { UniffiBridgeCore.webrtcStopControlPump(id) }
                .onFailure { println("WARN [RustEngineBridgeWebRtc] webrtcStopControlPump failed during disconnect: ${it.message}") }
        }
        UniffiBridgeCore.webrtcDisconnect()
        sessionId = null
    }

    /**
     * Stops the native encoded-frame pump for the current WebRTC session so a
     * late packet callback cannot race a decoder release. No-op when no
     * session/pump is running; idempotent by Rust design.
     */
    fun stopEncodedFramePump() {
        sessionId?.let { id ->
            runCatching { UniffiBridgeCore.webrtcStopEncodedFramePump(id) }
                .onFailure { println("WARN [RustEngineBridgeWebRtc] webrtcStopEncodedFramePump failed: ${it.message}") }
        }
    }

    fun isConnected(): Boolean = UniffiBridgeCore.webrtcIsConnected()

    fun sendInput(serialized: String) {
        UniffiBridgeCore.webrtcSendInput(serialized)
    }

    fun startFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) {
        UniffiBridgeCore.startWebrtcFramePump(frameCallback, metricsCallback)
    }

    fun startControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (String, Long, Long) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit = { _, _, _ -> },
    ) {
        UniffiBridgeCore.startWebrtcControlPump(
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
