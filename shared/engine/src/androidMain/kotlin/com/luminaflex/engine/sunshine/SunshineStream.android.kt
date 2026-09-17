package com.luminaflex.engine.sunshine

import android.view.Surface
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.engine.decode.EncodedVideoPacket
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

actual class SunshineStreamController actual constructor() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Attempt(val id: Long, val request: SunshineStreamRequest)
    private val generation = AtomicLong()
    private val closed = AtomicBoolean(false)
    private val request = MutableStateFlow<Attempt?>(null)
    private val surface = MutableStateFlow<Surface?>(null)
    private val mutableState = MutableStateFlow(SunshineStreamState())
    private val activeConnection = AtomicReference<uniffi.lumina_ffi.SunshineConnection?>(null)
    private data class PendingInput(val generation: Long, val connection: uniffi.lumina_ffi.SunshineConnection, val event: SunshineInputEvent)
    private val inputQueue = Channel<PendingInput>(capacity = 256)
    actual val state: StateFlow<SunshineStreamState> = mutableState.asStateFlow()

    init {
        scope.launch {
            for ((eventGeneration, connection, event) in inputQueue) {
                if (mutableState.value.phase != SunshineStreamPhase.STREAMING) continue
                if (eventGeneration != generation.get()) continue
                if (activeConnection.get() !== connection) continue
                try {
                    when (event) {
                        is SunshineInputEvent.MoveAbsolute -> connection.sendMouseMoveAbsolute(event.x, event.y)
                        is SunshineInputEvent.MoveRelative -> connection.sendMouseMoveRelative(event.dx, event.dy)
                        is SunshineInputEvent.Button -> connection.sendMouseButton(event.button.toUByte(), event.pressed)
                        is SunshineInputEvent.Scroll -> connection.sendScroll(event.dx, event.dy)
                        is SunshineInputEvent.Key -> connection.sendKey(event.keyCode.toUInt(), event.pressed)
                        is SunshineInputEvent.Text -> connection.sendText(event.text)
                    }
                } catch (error: Exception) {
                    if (eventGeneration == generation.get() && activeConnection.get() === connection) {
                        mutableState.value = SunshineStreamState(SunshineStreamPhase.FAILED, error = "Sunshine input was rejected. Reconnect to try again.")
                    }
                    runCatching { connection.stop() }
                }
            }
        }
        scope.launch {
            request.collectLatest { requested ->
                if (requested == null) {
                    mutableState.value = SunshineStreamState()
                    return@collectLatest
                }
                mutableState.value = SunshineStreamState(SunshineStreamPhase.WAITING_FOR_SURFACE, width = requested.request.width, height = requested.request.height)
                surface.collectLatest surfaceLoop@ { output ->
                    // Disposing a failed surface must not silently restart a failed request.
                    // Only an explicit start() creates a fresh attempt.
                    if (mutableState.value.phase == SunshineStreamPhase.FAILED) return@surfaceLoop
                    if (output == null || !output.isValid) {
                        mutableState.value = SunshineStreamState(SunshineStreamPhase.WAITING_FOR_SURFACE)
                        return@surfaceLoop
                    }
                    stream(requested.request, output)
                }
            }
        }
    }

    actual fun start(request: SunshineStreamRequest) {
        check(!closed.get()) { "Sunshine stream controller is closed" }
        require(request.host.isNotBlank() && request.identityJson.isNotBlank())
        require(request.codec in setOf("av1", "hevc", "h264"))
        require(request.width in 1..7680 && request.height in 1..4320)
        require(request.fps in 1..120 && request.bitrateKbps in 1..100_000)
        this.request.value = Attempt(generation.incrementAndGet(), request)
    }

    actual fun stop() { generation.incrementAndGet(); request.value = null }
    actual fun sendInput(event: SunshineInputEvent) {
        if (mutableState.value.phase == SunshineStreamPhase.STREAMING) {
            val connection = activeConnection.get() ?: return
            val result = inputQueue.trySend(PendingInput(generation.get(), connection, event))
            if (result.isFailure) {
                mutableState.value = SunshineStreamState(SunshineStreamPhase.FAILED, error = "Sunshine input queue is full; held input was released")
                generation.incrementAndGet()
                scope.launch(Dispatchers.IO) {
                    activeConnection.compareAndSet(connection, null)
                    connection.stop()
                }
            }
        }
    }
    actual fun close() {
        if (closed.compareAndSet(false, true)) {
            request.value = null
            surface.value = null
            inputQueue.close()
            scope.cancel()
        }
    }

    /** Called only by this controller's SurfaceView; never touches the global decoder. */
    fun attachSurface(output: Surface) {
        if (!closed.get() && output.isValid) surface.value = output
    }
    fun detachSurface(output: Surface) {
        if (!closed.get()) surface.compareAndSet(output, null)
    }

    private suspend fun stream(request: SunshineStreamRequest, output: Surface) {
        var connection: uniffi.lumina_ffi.SunshineConnection? = null
        var decoder: SunshineSurfaceDecoder? = null
        try {
            android.util.Log.d("LuminaSunshine", "Opening stream on surface ${System.identityHashCode(output)}")
            mutableState.value = SunshineStreamState(SunshineStreamPhase.CONNECTING, width = request.width, height = request.height)
            // Validate local decode capability before asking Sunshine to start a session.
            decoder = SunshineSurfaceDecoder(
                when (request.codec) {
                    "av1" -> VideoCodec.AV1
                    "hevc" -> VideoCodec.H265
                    else -> VideoCodec.H264
                },
                output,
            )
            ensureSunshineNative()
            connection = uniffi.lumina_ffi.SunshineConnection.open(
                request.host, request.identityJson, request.codec,
                request.width.toUInt(), request.height.toUInt(), request.fps.toUInt(), request.bitrateKbps.toUInt(),
            )
            android.util.Log.d("LuminaSunshine", "Stream negotiated")
            activeConnection.set(connection)
            currentCoroutineContext().ensureActive()
            var frameWidth = request.width
            var frameHeight = request.height
            var decoded = 0L
            var lastDecoded = SystemClock.elapsedRealtime()
            while (currentCoroutineContext().isActive && output.isValid) {
                check(SystemClock.elapsedRealtime() - lastDecoded < 15_000) { "No video frames were decoded" }
                val packet = connection.pollFrame()
                currentCoroutineContext().ensureActive()
                if (packet != null) { frameWidth = packet.width.toInt(); frameHeight = packet.height.toInt() }
                val rendered = if (packet == null) decoder.drainPending() else decoder.decode(EncodedVideoPacket(
                    packet.width.toInt(), packet.height.toInt(), packet.timestampUs.toLong(), packet.keyframe, packet.payload,
                ))
                if (rendered > 0) {
                    decoded += rendered
                    lastDecoded = SystemClock.elapsedRealtime()
                    mutableState.value = SunshineStreamState(
                        SunshineStreamPhase.STREAMING, decoded, frameWidth, frameHeight,
                    )
                }
                if (packet == null) delay(8)
            }
            // SurfaceHolder can report destruction after the native surface has
            // already become invalid. Do not leave the UI claiming a live stream
            // while waiting for the replacement surface callback.
            if (currentCoroutineContext().isActive && !output.isValid) {
                mutableState.value = SunshineStreamState(SunshineStreamPhase.WAITING_FOR_SURFACE)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.d("LuminaSunshine", "Stream ended: ${error.javaClass.simpleName}")
            mutableState.value = SunshineStreamState(
                SunshineStreamPhase.FAILED,
                error = when (error) {
                    is uniffi.lumina_ffi.SunshineException.Identity,
                    is uniffi.lumina_ffi.SunshineException.Pairing -> "Pair this phone with Sunshine again."
                    is uniffi.lumina_ffi.SunshineException.UnsupportedCodec -> "Sunshine cannot stream ${request.codec.uppercase()} from this computer."
                    is uniffi.lumina_ffi.SunshineException.Session -> "Sunshine is unavailable. Check that it is running and no other stream is active."
                    else -> "Sunshine video stopped. Check the connection and ${request.codec.uppercase()} decoder support, then retry."
                },
            )
        } finally {
            // Blocking native calls run on IO. collectLatest waits for this cleanup
            // before opening a replacement, including after surface recreation.
            android.util.Log.d("LuminaSunshine", "Releasing stream surface")
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { connection?.stop() }
                activeConnection.compareAndSet(connection, null)
                runCatching { connection?.destroy() }
                decoder?.release()
            }
        }
    }
}

actual suspend fun sunshineGenerateClientIdentity(deviceName: String): String = withContext(Dispatchers.IO) {
    ensureSunshineNative()
    uniffi.lumina_ffi.sunshineGenerateIdentity(deviceName)
}

actual suspend fun sunshinePairClient(host: String, pin: String, identityJson: String): String = withContext(Dispatchers.IO) {
    ensureSunshineNative()
    uniffi.lumina_ffi.sunshinePair(host, pin, identityJson)
}

actual fun sunshineAvailableCodecs(): Set<String> = buildSet {
    if (com.luminaflex.engine.decode.AndroidMediaCodecSupport.isDecoderAvailable(VideoCodec.AV1)) add("av1")
    if (com.luminaflex.engine.decode.AndroidMediaCodecSupport.isDecoderAvailable(VideoCodec.H265)) add("hevc")
    if (com.luminaflex.engine.decode.AndroidMediaCodecSupport.isDecoderAvailable(VideoCodec.H264)) add("h264")
}

/** Native Android adapter for [SunshineSession]; lifecycle remains in commonMain. */
internal class AndroidSunshineSessionBackend : SunshineSessionBackend<Surface> {
    override suspend fun open(request: SunshineStreamRequest, surface: Surface): SunshineSessionConnection {
        check(surface.isValid) { "Sunshine output surface is invalid" }
        ensureSunshineNative()
        val decoder = SunshineSurfaceDecoder(
            when (request.codec) {
                "av1" -> VideoCodec.AV1
                "hevc" -> VideoCodec.H265
                else -> VideoCodec.H264
            },
            surface,
        )
        val native = uniffi.lumina_ffi.SunshineConnection.open(
            request.host, request.identityJson, request.codec,
            request.width.toUInt(), request.height.toUInt(), request.fps.toUInt(), request.bitrateKbps.toUInt(),
        )
        return AndroidSunshineSessionConnection(native, decoder, request)
    }
}

private class AndroidSunshineSessionConnection(
    private val native: uniffi.lumina_ffi.SunshineConnection,
    private val decoder: SunshineSurfaceDecoder,
    private val request: SunshineStreamRequest,
) : SunshineSessionConnection {
    private var closed = false
    override suspend fun poll(): SunshineDecodedFrame? {
        check(!closed) { "Sunshine connection is closed" }
        val packet = native.pollFrame()
        val rendered = if (packet == null) decoder.drainPending() else decoder.decode(EncodedVideoPacket(
            packet.width.toInt(), packet.height.toInt(), packet.timestampUs.toLong(), packet.keyframe, packet.payload,
        ))
        return if (rendered > 0) SunshineDecodedFrame(
            packet?.width?.toInt() ?: request.width,
            packet?.height?.toInt() ?: request.height,
            rendered.toLong(),
        ) else null
    }

    override suspend fun sendInput(event: SunshineInputEvent) {
        when (event) {
            is SunshineInputEvent.MoveAbsolute -> native.sendMouseMoveAbsolute(event.x, event.y)
            is SunshineInputEvent.MoveRelative -> native.sendMouseMoveRelative(event.dx, event.dy)
            is SunshineInputEvent.Button -> native.sendMouseButton(event.button.toUByte(), event.pressed)
            is SunshineInputEvent.Scroll -> native.sendScroll(event.dx, event.dy)
            is SunshineInputEvent.Key -> native.sendKey(event.keyCode.toUInt(), event.pressed)
            is SunshineInputEvent.Text -> native.sendText(event.text)
        }
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        runCatching { native.stop() }
        runCatching { native.destroy() }
        decoder.release()
    }
}

private val sunshineNativeLoaded by lazy {
    System.setProperty("jna.nounpack", "true")
    System.loadLibrary("lumina_ffi")
    true
}
private fun ensureSunshineNative() { check(sunshineNativeLoaded) }
