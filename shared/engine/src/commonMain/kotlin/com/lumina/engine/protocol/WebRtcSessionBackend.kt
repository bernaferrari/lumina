package com.lumina.engine.protocol

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.engine.rust.RustStreamMetrics
import com.lumina.engine.rust.RustVideoFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Native lifecycle of one owned WebRTC viewer; ordinary commands remain on its bridge. */
internal interface WebRtcSessionBackend {
    fun initialize(session: NegotiatedSession, certPath: String)
    fun connect(session: NegotiatedSession, certPath: String)
    fun startFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit)
    fun startControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit,
    )
    fun fetchDisplays(): List<RemoteDisplay>
    fun getDisplays(): List<RemoteDisplay>
    suspend fun cursorPresentation(): CursorPresentation = CursorPresentation.Unspecified
    suspend fun isConnected(): Boolean
    fun stopAudio()
    fun disconnectWebRtc()
    fun close()
}

internal class BridgeWebRtcSessionBackend(private val bridge: RustEngineBridge) : WebRtcSessionBackend {
    override fun initialize(session: NegotiatedSession, certPath: String) = bridge.initialize(
        sessionId = session.sessionId,
        relayEndpoint = session.relayEndpoint,
        capabilitiesJson = bridge.serializeCapabilities(session.agreed, session.hostAddress, certPath),
    )

    override fun connect(session: NegotiatedSession, certPath: String) {
        bridge.setSessionCredential(session.e2eeCredential)
        bridge.webrtcConnect(
            signalingUrl = requireNotNull(session.relayEndpoint),
            sessionId = session.sessionId,
            sessionToken = session.relayToken,
            certPath = certPath,
            stunUrl = session.iceServers.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) },
        )
    }

    override fun startFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) =
        bridge.startWebrtcFramePump(frameCallback, metricsCallback)

    override fun startControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit,
    ) = bridge.startWebrtcControlPump(
        clipboardTextCallback,
        clipboardImageCallback,
        fileProgressCallback,
        collabCursorCallback,
        collabParticipantCallback,
        audioCallback,
        chatCallback,
    )

    override fun fetchDisplays(): List<RemoteDisplay> = bridge.fetchDisplays()
    override fun getDisplays(): List<RemoteDisplay> = bridge.getDisplays()
    override suspend fun cursorPresentation(): CursorPresentation = withContext(Dispatchers.IO) {
        queryCursorPresentation(bridge::desktopCompanionRequest)
    }
    override suspend fun isConnected(): Boolean = withContext(Dispatchers.IO) { bridge.webrtcIsConnected() }
    override fun stopAudio() = bridge.stopAudio()
    override fun disconnectWebRtc() = bridge.webrtcDisconnect()
    override fun close() = bridge.disconnect()
}
