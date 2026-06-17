package com.luminaflex.engine.vnc

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.Resolution
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.platform.PlatformRust
import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.ClipboardPayload
import com.luminaflex.engine.protocol.FileTransferHandle
import com.luminaflex.engine.protocol.FileTransferProgress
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

/** RFB 3.8 viewer — Rust [lumina-vnc] TCP client on every platform (Android, iOS, desktop). */
class VncProtocolEngine(
    private val fileChannel: VncFileChannel = VncFileChannel(),
) : ProtocolEngine {
    override val transport: TransportType = TransportType.VNC
    override var isConnected: Boolean = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var sessionJob: Job? = null

    private val _videoFrames = MutableSharedFlow<VideoFrame>(extraBufferCapacity = 2)
    private val _clipboard = MutableSharedFlow<String>(extraBufferCapacity = 4)
    private val _metrics = MutableStateFlow(StreamMetrics())
    private val _displays = MutableStateFlow<List<RemoteDisplay>>(emptyList())

    private var pointerX = 0
    private var pointerY = 0
    private var buttonMask = 0
    private var vncHostAddress: String? = null

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.asSharedFlow()
    override fun observeFileTransferProgress(): Flow<FileTransferProgress> = fileChannel.progress
    override fun observeClipboard(): Flow<String> = _clipboard.asSharedFlow()
    override fun observeMetrics(): Flow<StreamMetrics> = _metrics.asStateFlow()
    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = runCatching {
        disconnect().getOrThrow()
        val endpoint = parseVncEndpoint(session.hostAddress)
            ?: error("VNC host address missing (expected vnc://host:5900 or host:5900)")
        vncHostAddress = session.hostAddress
        val address = buildRustVncEndpoint(endpoint)
        PlatformRust.vncConnect(address, endpoint.password)
        isConnected = true

        val width = PlatformRust.vncWidth()
        val height = PlatformRust.vncHeight()
        val name = PlatformRust.vncDesktopName()

        _displays.value = listOf(
            RemoteDisplay(
                index = 0,
                width = width,
                height = height,
                name = name.ifBlank { "VNC Display" },
                primary = true,
            ),
        )
        _metrics.value = StreamMetrics(resolution = Resolution(width, height))
        sessionJob = scope.launch { pumpFrames() }
        runCatching { fileChannel.open(vncHostAddress) }
    }

    override suspend fun disconnect(): Result<Unit> = runCatching {
        sessionJob?.cancel()
        sessionJob = null
        if (isConnected) {
            PlatformRust.vncDisconnect()
        }
        isConnected = false
        pointerX = 0
        pointerY = 0
        buttonMask = 0
        _displays.value = emptyList()
        vncHostAddress = null
        fileChannel.close()
    }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = runCatching {
        check(isConnected) { "VNC not connected" }
        when (event) {
            is InputEvent.MouseMove -> {
                pointerX = event.x
                pointerY = event.y
                PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
            }
            is InputEvent.MouseButton -> {
                val bit = when (event.button) {
                    0 -> 1
                    1 -> 4
                    2 -> 2
                    else -> 1 shl event.button.coerceAtMost(7)
                }
                buttonMask = if (event.pressed) buttonMask or bit else buttonMask and bit.inv()
                PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
            }
            is InputEvent.MouseScroll -> {
                val scrollBit = if (event.deltaY < 0) 8 else 16
                PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask or scrollBit)
                PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
            }
            is InputEvent.Key -> PlatformRust.vncSendKey(event.keyCode, event.pressed)
            is InputEvent.Text -> event.text.forEach { ch ->
                PlatformRust.vncSendKey(ch.code, true)
                PlatformRust.vncSendKey(ch.code, false)
            }
            is InputEvent.PasteText -> event.text.forEach { ch ->
                PlatformRust.vncSendKey(ch.code, true)
                PlatformRust.vncSendKey(ch.code, false)
            }
            is InputEvent.Touch -> {
                when (event.action) {
                    com.luminaflex.engine.protocol.TouchAction.DOWN,
                    com.luminaflex.engine.protocol.TouchAction.MOVE,
                    -> {
                        pointerX = event.x.toInt()
                        pointerY = event.y.toInt()
                        PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
                    }
                    com.luminaflex.engine.protocol.TouchAction.UP -> {
                        pointerX = event.x.toInt()
                        pointerY = event.y.toInt()
                        buttonMask = 0
                        PlatformRust.vncSendPointer(pointerX, pointerY, 0)
                    }
                    com.luminaflex.engine.protocol.TouchAction.CANCEL -> {
                        buttonMask = 0
                        PlatformRust.vncSendPointer(pointerX, pointerY, 0)
                    }
                }
            }
            is InputEvent.Stylus -> {
                pointerX = event.x.toInt()
                pointerY = event.y.toInt()
                val pressed = event.action != com.luminaflex.engine.protocol.TouchAction.UP &&
                    event.action != com.luminaflex.engine.protocol.TouchAction.CANCEL
                buttonMask = if (pressed) 1 else 0
                PlatformRust.vncSendPointer(pointerX, pointerY, buttonMask)
            }
        }
    }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runCatching {
        val text = data.text?.trim().orEmpty()
        if (text.isNotEmpty()) {
            PlatformRust.vncSendClipboard(text)
        }
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
        runCatching {
            if (!fileChannel.isOpen()) {
                fileChannel.open(vncHostAddress)
            }
            check(fileChannel.isOpen()) {
                "File transfer requires a Lumina QUIC service on the same host (port $LUMINA_DEFAULT_PORT)."
            }
            val id = fileChannel.startTransfer(request.path, request.direction)
            FileTransferHandle(id = id, totalBytes = 0)
        }

    override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> =
        runCatching {
            if (!fileChannel.isOpen()) {
                fileChannel.open(vncHostAddress)
            }
            val id = fileChannel.requestDownload(remotePath)
            FileTransferHandle(id = id, totalBytes = 0)
        }

    override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
    override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)

    private suspend fun pumpFrames() {
        var frames = 0
        var windowStart = Clock.System.now().toEpochMilliseconds()
        try {
            while (scope.isActive && isConnected) {
                PlatformRust.vncRequestFrame()
                val frame = PlatformRust.vncPoll { text ->
                    val trimmed = text.trim()
                    if (trimmed.isNotEmpty()) {
                        _clipboard.tryEmit(trimmed)
                    }
                }
                if (frame != null) {
                    val timestampUs = Clock.System.now().toEpochMilliseconds() * 1_000
                    _videoFrames.tryEmit(frame.copy(timestampUs = timestampUs))
                    frames++
                    val now = Clock.System.now().toEpochMilliseconds()
                    if (now - windowStart >= 1_000) {
                        _metrics.value = _metrics.value.copy(
                            fps = frames.toDouble(),
                            resolution = Resolution(frame.width, frame.height),
                        )
                        frames = 0
                        windowStart = now
                    }
                }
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

private fun buildRustVncEndpoint(endpoint: VncEndpoint): String {
    val passwordPrefix = endpoint.password?.let { "$it@" }.orEmpty()
    return "vnc://$passwordPrefix${endpoint.host}:${endpoint.port}"
}