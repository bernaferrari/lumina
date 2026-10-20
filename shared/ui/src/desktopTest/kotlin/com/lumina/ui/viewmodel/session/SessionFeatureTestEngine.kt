package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import kotlinx.coroutines.flow.emptyFlow

/** Tests pass through the same ProtocolEngine seam that production controllers use. */
internal open class SessionFeatureTestEngine : ProtocolEngine {
    override val transport = TransportType.QUIC
    override var isConnected = true
    override var sessionGeneration = 1L
    override val scrollDirectionHandledByHost = true

    // Positive feature fixtures explicitly model a peer that advertised these actions.
    override var supportsSwitchSides = true
    override var supportsSessionTransfer = true
    var chat: suspend (String) -> Unit = {}
    var whiteboard: suspend (String) -> Unit = {}
    var switchSides: suspend () -> Unit = {}
    var reverseScroll: suspend (Boolean) -> Unit = {}
    var listTunnels: suspend () -> List<String> = { emptyList() }
    var openTunnel: suspend (Int) -> String = { "tunnel" }
    var closeTunnel: suspend (String) -> Unit = {}
    var screenshot: suspend () -> VideoFrame = { error("No test frame") }
    var transfer: suspend (String, String, String, String?) -> Unit = { _, _, _, _ -> }
    var vpnStart: suspend (String) -> Unit = {}
    var vpnStop: suspend () -> Unit = {}
    override suspend fun sendChat(text: String) = runCatching { chat(text) }
    override suspend fun sendWhiteboard(pathsJson: String) = runCatching { whiteboard(pathsJson) }
    override suspend fun requestSwitchSides() = runCatching { switchSides() }
    override suspend fun setReverseScroll(enabled: Boolean) = runCatching { reverseScroll(enabled) }
    override suspend fun listTcpTunnels() = runCatching { listTunnels() }
    override suspend fun openTcpTunnel(localPort: Int) = runCatching { openTunnel(localPort) }
    override suspend fun closeTcpTunnel(tunnelId: String) = runCatching { closeTunnel(tunnelId) }
    override suspend fun captureScreenshot() = runCatching { screenshot() }
    override suspend fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?) =
        runCatching { transfer(transferId, fromDevice, toDevice, message) }
    override suspend fun startVpnTunnel(configJson: String) = runCatching { vpnStart(configJson) }
    override suspend fun stopVpnTunnel() = runCatching { vpnStop() }
    override suspend fun connect(session: NegotiatedSession) = Result.success(Unit)
    override suspend fun disconnect() = Result.success(Unit)
    override fun observeVideoFrames() = emptyFlow<VideoFrame>()
    override fun observeMetrics() = emptyFlow<StreamMetrics>()
    override suspend fun sendInputEvent(event: InputEvent) = Result.success(Unit)
    override suspend fun sendClipboard(data: ClipboardPayload) = Result.success(Unit)
    override suspend fun requestFileTransfer(request: FileTransferRequest) = Result.success(FileTransferHandle("test", 0))
    override suspend fun startAudio() = Result.success(Unit)
    override suspend fun stopAudio() = Result.success(Unit)
    override suspend fun sendAudioFrame(frame: AudioFrame) = Result.success(Unit)
}
