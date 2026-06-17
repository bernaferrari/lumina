package com.luminaflex.engine.vnc

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.Resolution
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.ClipboardPayload
import com.luminaflex.engine.protocol.FileTransferHandle
import com.luminaflex.engine.protocol.FileTransferRequest
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.VideoFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Clock

/** RFB 3.8 viewer engine — Raw encoding, None + VNC password auth. */
class VncProtocolEngine : ProtocolEngine {
    override val transport: TransportType = TransportType.VNC
    override var isConnected: Boolean = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var sessionJob: Job? = null
    private var client: VncRfbClient? = null

    private val _videoFrames = MutableSharedFlow<VideoFrame>(extraBufferCapacity = 2)
    private val _clipboard = MutableSharedFlow<String>(extraBufferCapacity = 4)
    private val _metrics = MutableStateFlow(StreamMetrics())
    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())

    private var pointerX = 0
    private var pointerY = 0
    private var buttonMask = 0

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.asSharedFlow()
    override fun observeClipboard(): Flow<String> = _clipboard.asSharedFlow()
    override fun observeMetrics(): Flow<StreamMetrics> = _metrics.asStateFlow()
    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = runCatching {
        disconnect().getOrThrow()
        val endpoint = parseVncEndpoint(session.hostAddress)
            ?: error("VNC host address missing (expected vnc://host:5900 or host:5900)")
        val rfb = VncRfbClient(password = endpoint.password)
        rfb.connect(endpoint)
        client = rfb
        isConnected = true

        _displays.value = listOf(
            RemoteDisplay(
                index = 0,
                width = rfb.width,
                height = rfb.height,
                name = rfb.desktopName.ifBlank { "VNC Display" },
                primary = true,
            ),
        )
        _metrics.value = StreamMetrics(resolution = Resolution(rfb.width, rfb.height))

        sessionJob = scope.launch { pumpFrames(rfb) }
    }

    override suspend fun disconnect(): Result<Unit> = runCatching {
        sessionJob?.cancel()
        sessionJob = null
        client?.close()
        client = null
        isConnected = false
        pointerX = 0
        pointerY = 0
        buttonMask = 0
        _displays.value = emptyList()
    }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = runCatching {
        val rfb = client ?: error("VNC not connected")
        when (event) {
            is InputEvent.MouseMove -> {
                pointerX = event.x
                pointerY = event.y
                rfb.sendPointerEvent(pointerX, pointerY, buttonMask)
            }
            is InputEvent.MouseButton -> {
                val bit = when (event.button) {
                    0 -> 1
                    1 -> 4
                    2 -> 2
                    else -> 1 shl event.button.coerceAtMost(7)
                }
                buttonMask = if (event.pressed) buttonMask or bit else buttonMask and bit.inv()
                rfb.sendPointerEvent(pointerX, pointerY, buttonMask)
            }
            is InputEvent.MouseScroll -> {
                val scrollBit = if (event.deltaY < 0) 8 else 16
                rfb.sendPointerEvent(pointerX, pointerY, buttonMask or scrollBit)
                rfb.sendPointerEvent(pointerX, pointerY, buttonMask)
            }
            is InputEvent.Key -> rfb.sendKeyEvent(event.keyCode, event.pressed)
            is InputEvent.Text -> event.text.forEach { ch ->
                rfb.sendKeyEvent(ch.code, true)
                rfb.sendKeyEvent(ch.code, false)
            }
            is InputEvent.PasteText -> event.text.forEach { ch ->
                rfb.sendKeyEvent(ch.code, true)
                rfb.sendKeyEvent(ch.code, false)
            }
            is InputEvent.Touch -> {
                when (event.action) {
                    com.luminaflex.engine.protocol.TouchAction.DOWN,
                    com.luminaflex.engine.protocol.TouchAction.MOVE,
                    -> {
                        pointerX = event.x.toInt()
                        pointerY = event.y.toInt()
                        rfb.sendPointerEvent(pointerX, pointerY, buttonMask)
                    }
                    com.luminaflex.engine.protocol.TouchAction.UP -> {
                        pointerX = event.x.toInt()
                        pointerY = event.y.toInt()
                        buttonMask = 0
                        rfb.sendPointerEvent(pointerX, pointerY, 0)
                    }
                    com.luminaflex.engine.protocol.TouchAction.CANCEL -> {
                        buttonMask = 0
                        rfb.sendPointerEvent(pointerX, pointerY, 0)
                    }
                }
            }
            is InputEvent.Stylus -> {
                pointerX = event.x.toInt()
                pointerY = event.y.toInt()
                val pressed = event.action != com.luminaflex.engine.protocol.TouchAction.UP &&
                    event.action != com.luminaflex.engine.protocol.TouchAction.CANCEL
                buttonMask = if (pressed) 1 else 0
                rfb.sendPointerEvent(pointerX, pointerY, buttonMask)
            }
        }
    }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runCatching {
        val rfb = client ?: error("VNC not connected")
        val text = data.text?.trim().orEmpty()
        if (text.isNotEmpty()) {
            rfb.sendClientCutText(text)
        }
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
        Result.failure(UnsupportedOperationException("VNC file transfer pending"))

    override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
    override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)

    private suspend fun pumpFrames(rfb: VncRfbClient) {
        var frames = 0
        var windowStart = Clock.System.now().toEpochMilliseconds()
        try {
            while (scope.isActive && isConnected) {
                rfb.requestFramebufferUpdate(incremental = frames > 0)
                rfb.readServerMessage(
                    onFrame = { _, width, height ->
                        val rgba = rfb.copyFramebufferRgba()
                        val timestampUs = Clock.System.now().toEpochMilliseconds() * 1_000
                        _videoFrames.tryEmit(
                            VideoFrame(
                                width = width,
                                height = height,
                                timestampUs = timestampUs,
                                data = rgba,
                                stride = width * 4,
                            ),
                        )
                        frames++
                        val now = Clock.System.now().toEpochMilliseconds()
                        if (now - windowStart >= 1_000) {
                            _metrics.value = _metrics.value.copy(
                                fps = frames.toDouble(),
                                resolution = Resolution(width, height),
                            )
                            frames = 0
                            windowStart = now
                        }
                    },
                    onClipboard = { text ->
                        val trimmed = text.trim()
                        if (trimmed.isNotEmpty()) {
                            _clipboard.tryEmit(trimmed)
                        }
                    },
                )
                delay(16)
            }
        } catch (_: CancellationException) {
            // expected on disconnect
        } catch (error: Throwable) {
            isConnected = false
            _metrics.value = _metrics.value.copy(fps = 0.0)
            throw error
        }
    }
}