package com.lumina.engine.gliff

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.decode.EncodedVideoPacket
import com.lumina.engine.decode.PlatformVideoDecoder
import com.lumina.engine.decode.createPlatformVideoDecoder
import com.lumina.engine.platform.GliffNativeConnection
import com.lumina.engine.platform.GliffPlatform
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.ConnectionEvent
import com.lumina.engine.protocol.CursorPresentation
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteCursor
import com.lumina.engine.protocol.RemoteCursorShape
import com.lumina.engine.protocol.RustStreamChannels
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.protocol.unsupportedProtocolOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.TimeSource

/** Gliff over a verified SSH session; encoded packets stay ordered through the decoder. */
class GliffProtocolEngine(private val scope: CoroutineScope) : ProtocolEngine {
    override val transport = TransportType.GLIFF

    @Volatile override var isConnected = false
        private set
    private var connection: GliffNativeConnection? = null
    private var endpoint: String? = null
    override val connectedEndpoint: String? get() = endpoint
    private var decoder: PlatformVideoDecoder? = null
    private var pump: Job? = null
    private var width = 0
    private var height = 0
    private var scale = 1.0
    private var extradata = byteArrayOf()
    private var generation = 0L
    private val streams = RustStreamChannels()
    private val events = Channel<ConnectionEvent>(Channel.UNLIMITED)
    private val inputLock = Mutex()
    private val cursor = MutableStateFlow<RemoteCursor?>(null)
    override val cursorPresentation: CursorPresentation get() = CursorPresentation.Metadata
    override fun observeRemoteCursor(): Flow<RemoteCursor?> = cursor.asStateFlow()
    override fun observeVideoFrames(): Flow<VideoFrame> = streams.videoFrames
    override fun observeMetrics(): Flow<StreamMetrics> = streams.metrics
    override fun observeClipboard(): Flow<ClipboardPayload> = streams.clipboard
    override fun observeConnectionEvents(): Flow<ConnectionEvent> = events.receiveAsFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = try {
        disconnect()
        val profile = requireNotNull(session.gliff) { "Missing Gliff connection details" }
        val password = requireNotNull(session.gliffPassword) { "Enter the computer password" }
        // The native open is blocking. Retain its result even when the caller
        // cancels so cleanup can close the exact session it created.
        val opened = withContext(NonCancellable + Dispatchers.IO) { GliffPlatform.open(profile, password, 1920, 1080) }
        connection = opened
        currentCoroutineContext().ensureActive()
        endpoint = profile.host
        generation = Random.nextLong(1, Long.MAX_VALUE)
        val sessionGeneration = generation
        val presentationClock = TimeSource.Monotonic.markNow()
        val presented = Channel<Long>(Channel.CONFLATED)
        isConnected = true
        pump = scope.launch(Dispatchers.IO) {
            try {
                val pendingFrames = GliffFrameWindow()
                var lastTimestamp = 0L
                var lastAck = TimeSource.Monotonic.markNow()
                while (isActive && isConnected) {
                    val presentedTimestamp = presented.tryReceive().getOrNull()
                    if (presentedTimestamp != null) {
                        val acknowledged = pendingFrames.presented(presentedTimestamp)
                        if (acknowledged != null) {
                            opened.acknowledge(acknowledged, Clock.System.now().toEpochMilliseconds())
                            lastAck = TimeSource.Monotonic.markNow()
                        }
                    }
                    // A discarded frame cannot trigger a presentation callback. Periodically
                    // release the server's cumulative window so a recovery keyframe can arrive.
                    if (!pendingFrames.isEmpty && lastAck.elapsedNow().inWholeMilliseconds >= 500) {
                        opened.acknowledge(pendingFrames.releaseLatest()!!, Clock.System.now().toEpochMilliseconds())
                        lastAck = TimeSource.Monotonic.markNow()
                    }
                    // Do not feed more reference frames than the decoder can hold.
                    // The bounded native queue then applies backpressure to SSH.
                    if (pendingFrames.isFull) {
                        delay(5)
                        continue
                    }
                    val event = opened.poll()
                    if (event == null) {
                        delay(5)
                        continue
                    }
                    when (event.kind) {
                        "config" -> {
                            val streamChanged = decoder == null ||
                                width != event.width ||
                                height != event.height ||
                                !extradata.contentEquals(event.data)
                            width = event.width
                            height = event.height
                            scale = event.scaleMilli / 1000.0
                            extradata = event.data
                            // Gliff also sends configuration updates for frame-rate changes.
                            // Those updates do not include a keyframe, so preserve decoder state.
                            if (!streamChanged) continue
                            decoder?.release()
                            decoder = createPlatformVideoDecoder(
                                VideoCodec.H264,
                                sessionGeneration,
                                onRecoveryNeeded = { runCatching { opened.requestKeyframe() } },
                                onDecodedFrame = { frame ->
                                    if (isConnected && generation == sessionGeneration) {
                                        presented.trySend(frame.timestampUs)
                                        streams.emitFrame(frame.copy(nativeSessionGeneration = sessionGeneration))
                                    }
                                },
                            )
                        }
                        "frame" -> {
                            val active = requireNotNull(decoder) { "Gliff sent video before configuration" }
                            val data = if (event.keyframe && extradata.isNotEmpty()) extradata + event.data else event.data
                            // Gliff timestamps are Unix time; Android surfaces schedule against a
                            // monotonic clock. Use a local timeline to avoid queuing frames far
                            // into the future and eventually exhausting the decoder buffers.
                            val timestamp = maxOf(lastTimestamp + 1, presentationClock.elapsedNow().inWholeMicroseconds)
                            lastTimestamp = timestamp
                            pendingFrames.add(timestamp, event.frameId)
                            active.decode(EncodedVideoPacket(width, height, timestamp, event.keyframe, data))
                                ?.let { frame ->
                                    presented.trySend(frame.timestampUs)
                                    streams.emitFrame(frame.copy(nativeSessionGeneration = sessionGeneration))
                                }
                        }
                        "error" -> error(event.message)
                        "clipboard" -> streams.emitClipboardText(event.message)
                        "clipboard-image" -> streams.emitClipboardImage(event.message, event.data)
                        "cursor-shape" -> {
                            val pixels = event.width.toLong() * event.height * 4
                            if (event.width in 1..256 &&
                                event.height in 1..256 &&
                                pixels == event.data.size.toLong() &&
                                event.hotX in 0 until event.width &&
                                event.hotY in 0 until event.height
                            ) {
                                val rgba = event.data.copyOf()
                                for (i in rgba.indices step 4) {
                                    val blue = rgba[i]
                                    rgba[i] = rgba[i + 2]
                                    rgba[i + 2] = blue
                                }
                                val shape = RemoteCursorShape(event.width, event.height, event.hotX, event.hotY, rgba)
                                cursor.update { old -> RemoteCursor(0, old?.visible ?: true, old?.x ?: 0f, old?.y ?: 0f, shape) }
                            }
                        }
                        "cursor-position" -> if (width > 0 && height > 0) {
                            cursor.update { old ->
                                old?.copy(
                                    visible = event.visible,
                                    x = (event.x * scale / width).toFloat(),
                                    y = (event.y * scale / height).toFloat(),
                                )
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isConnected) {
                    isConnected = false
                    events.trySend(ConnectionEvent.UnrecoverableError(error))
                }
            }
        }
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) { disconnect() }
        throw cancelled
    } catch (error: Exception) {
        withContext(NonCancellable) { disconnect() }
        Result.failure(error)
    }

    override suspend fun disconnect(): Result<Unit> = try {
        isConnected = false
        pump?.cancelAndJoin()
        pump = null
        withContext(Dispatchers.IO) {
            decoder?.release()
            decoder = null
            connection?.close()
            connection = null
        }
        endpoint = null
        streams.clearVideoFrames()
        cursor.value = null
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = try {
        val c = connection.takeIf { isConnected } ?: error("Gliff is disconnected")
        inputLock.withLock {
            withContext(Dispatchers.IO) {
                when (event) {
                    is InputEvent.MouseMove -> {
                        c.pointer(event.x / scale, event.y / scale)
                        if (width > 0 && height > 0) {
                            cursor.update { old ->
                                old?.copy(
                                    x = event.x.toFloat() / width,
                                    y = event.y.toFloat() / height,
                                    visible = true,
                                )
                            }
                        }
                    }
                    is InputEvent.MouseButton -> c.button(
                        when (event.button) {
                            0 -> 0x110
                            1 -> 0x111
                            2 -> 0x112
                            else -> error("Unsupported mouse button")
                        },
                        event.pressed,
                    )
                    is InputEvent.MouseScroll -> {
                        if (event.deltaX != 0) c.scroll(true, event.deltaX.toDouble())
                        if (event.deltaY != 0) c.scroll(false, event.deltaY.toDouble())
                    }
                    is InputEvent.Key -> c.key(
                        requireNotNull(windowsKeyToEvdev(event.keyCode)) { "Unsupported key: 0x${event.keyCode.toString(16)}" },
                        event.pressed,
                    )
                    is InputEvent.Text -> GliffEvdevTyping.typeText(c, event.text)
                    is InputEvent.PasteText -> GliffEvdevTyping.pasteText(c, event.text)
                    else -> error("This input needs Gliff clipboard support")
                }
            }
        }
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }
    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = try {
        val c = connection.takeIf { isConnected } ?: error("Gliff is disconnected")
        val text = data.text
        val image = data.imageBytes
        inputLock.withLock {
            withContext(Dispatchers.IO) {
                when {
                    text != null -> c.clipboardText(text)
                    image != null -> c.clipboardImage(requireNotNull(data.imageMimeType), image)
                    else -> error("This clipboard item is not supported")
                }
            }
        }
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }
    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
        unsupportedProtocolOperation("Gliff file transfer is not available")
    override suspend fun startAudio(): Result<Unit> = unsupportedProtocolOperation("Gliff audio is not available")
    override suspend fun stopAudio(): Result<Unit> = unsupportedProtocolOperation("Gliff audio is not available")
    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = unsupportedProtocolOperation("Gliff audio is not available")
}

/** Tracks the ordered frames retained by the decoder; acknowledgements are cumulative. */
internal class GliffFrameWindow {
    private val pending = ArrayDeque<Pair<Long, Long>>()
    val isEmpty: Boolean get() = pending.isEmpty()
    val isFull: Boolean get() = pending.size >= 4

    fun add(timestampUs: Long, frameId: Long) {
        pending.addLast(timestampUs to frameId)
    }

    fun presented(timestampUs: Long): Long? {
        var last: Long? = null
        while (pending.isNotEmpty() && pending.first().first <= timestampUs) {
            last = pending.removeFirst().second
        }
        return last
    }

    fun releaseLatest(): Long? {
        val last = pending.lastOrNull()?.second
        pending.clear()
        return last
    }
}
