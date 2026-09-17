package com.luminaflex.engine.sunshine

import android.view.Surface
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.engine.decode.EncodedVideoPacket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

actual class SunshineStreamController actual constructor() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Attempt(val id: Long, val request: SunshineStreamRequest)
    private val generation = AtomicLong()
    private val request = MutableStateFlow<Attempt?>(null)
    private val surface = MutableStateFlow<Surface?>(null)
    private val mutableState = MutableStateFlow(SunshineStreamState())
    actual val state: StateFlow<SunshineStreamState> = mutableState.asStateFlow()

    init {
        scope.launch {
            request.collectLatest { requested ->
                if (requested == null) {
                    mutableState.value = SunshineStreamState()
                    return@collectLatest
                }
                surface.collectLatest surfaceLoop@ { output ->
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
        require(request.host.isNotBlank() && request.identityJson.isNotBlank())
        require(request.codec in setOf("av1", "hevc"))
        require(request.width in 1..7680 && request.height in 1..4320)
        require(request.fps in 1..120 && request.bitrateKbps in 1..100_000)
        this.request.value = Attempt(generation.incrementAndGet(), request)
    }

    actual fun stop() { request.value = null }
    actual fun close() { scope.cancel(); surface.value = null }

    /** Called only by this controller's SurfaceView; never touches the global decoder. */
    fun attachSurface(output: Surface) { surface.value = output }
    fun detachSurface(output: Surface) { surface.compareAndSet(output, null) }

    private suspend fun stream(request: SunshineStreamRequest, output: Surface) {
        var connection: uniffi.lumina_ffi.SunshineConnection? = null
        var decoder: SunshineSurfaceDecoder? = null
        try {
            mutableState.value = SunshineStreamState(SunshineStreamPhase.CONNECTING)
            // Validate local decode capability before asking Sunshine to start a session.
            decoder = SunshineSurfaceDecoder(if (request.codec == "av1") VideoCodec.AV1 else VideoCodec.H265, output)
            ensureSunshineNative()
            connection = uniffi.lumina_ffi.SunshineConnection.open(
                request.host, request.identityJson, request.codec,
                request.width.toUInt(), request.height.toUInt(), request.fps.toUInt(), request.bitrateKbps.toUInt(),
            )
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
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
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
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { connection?.stop() }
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

private val sunshineNativeLoaded by lazy {
    System.setProperty("jna.nounpack", "true")
    System.loadLibrary("lumina_ffi")
    true
}
private fun ensureSunshineNative() { check(sunshineNativeLoaded) }
