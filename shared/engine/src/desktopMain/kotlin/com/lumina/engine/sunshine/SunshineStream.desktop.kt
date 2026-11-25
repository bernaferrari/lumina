package com.lumina.engine.sunshine

import com.lumina.domain.logging.LuminaLog
import com.lumina.engine.audio.RemoteAudioPlayer
import com.lumina.engine.audio.SunshineAudioJitterBuffer
import com.lumina.engine.audio.SunshineAudioPacket
import com.lumina.engine.rust.NativeLibraryLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

actual class SunshineStreamController actual constructor() {
    private val backend = DesktopSunshineSessionBackend()
    private val session = SunshineSession(backend)

    init {
        // Desktop can decode before a native view exists. Without this logical
        // surface the shared session stays in WAITING_FOR_SURFACE forever.
        session.attachSurface(Unit)
    }

    actual val state = session.state
    actual fun start(request: SunshineStreamRequest) {
        val comparison = System.getenv("LUMINA_SUNSHINE_COMPARISON")
        val effective = desktopSunshineComparisonRequest(request, comparison)
        if (!comparison.isNullOrEmpty()) {
            LuminaLog.info(
                "SunshineStream",
                "LUMINA_SUNSHINE_COMPARISON width=${effective.width} height=${effective.height} " +
                    "fps=${effective.fps} bitrateKbps=${effective.bitrateKbps} codec=${effective.codec}",
            )
        }
        session.start(effective)
    }
    actual fun stop() = session.stop()
    actual fun sendInput(event: SunshineInputEvent): InputAdmission = session.sendInput(event)
    actual fun sendInputs(events: List<SunshineInputEvent>): InputAdmission = session.sendInputs(events)
    actual suspend fun sendInputsAwaitingDelivery(events: List<SunshineInputEvent>, onlySessionGeneration: Long): SunshineInputDelivery =
        session.sendInputsAwaitingDelivery(events, onlySessionGeneration)
    actual fun close() = session.close()

    /** Clear the connection's borrowed pointer before releasing the UI-owned view. */
    fun attachPresentationView(handle: Long) = backend.attachPresentationView(handle)
    fun detachPresentationView(handle: Long) = backend.detachPresentationView(handle)
    internal fun captureNativeScreenshot(): SunshineScreenshot? = backend.captureScreenshot()
}

actual suspend fun SunshineStreamController.captureScreenshot(): SunshineScreenshot? = withContext(Dispatchers.IO) {
    captureNativeScreenshot() ?: state.value.lastFrame
}

actual suspend fun sunshineGenerateClientIdentity(deviceName: String): String = withContext(Dispatchers.IO) {
    NativeLibraryLoader.ensureLoaded()
    uniffi.lumina_ffi.sunshineGenerateIdentity(deviceName)
}

actual suspend fun sunshinePairClient(host: String, pin: String, identityJson: String): String = withContext(Dispatchers.IO) {
    NativeLibraryLoader.ensureLoaded()
    uniffi.lumina_ffi.sunshinePair(host, pin, identityJson)
}

/**
 * Ask the native decoder registry which Sunshine codecs can actually be
 * constructed in this build and on this machine. An unavailable decoder is
 * intentionally omitted rather than advertised optimistically.
 */
actual fun sunshineAvailableCodecs(): Set<String> {
    ensureSunshineNative()
    return uniffi.lumina_ffi.sunshineAvailableCodecs().toSet()
}

actual fun sunshinePlaybackCapabilities(): Set<SunshinePlaybackCapability> = setOf(
    SunshinePlaybackCapability.VIDEO,
    SunshinePlaybackCapability.AUDIO,
)

/** JVM adapter for the shared Sunshine lifecycle and native QUIC session. */
private class DesktopSunshineSessionBackend : SunshineSessionBackend<Unit> {
    private val surfaceLock = Any()
    private var active: uniffi.lumina_ffi.SunshineConnection? = null
    private val attachedViews = LinkedHashSet<Long>()
    private var viewHandle = 0L

    fun attachPresentationView(handle: Long) {
        require(handle != 0L)
        synchronized(surfaceLock) {
            if (viewHandle == handle) return
            attachedViews.remove(handle)
            attachedViews.add(handle)
            viewHandle = handle
            active?.setPresentationView(handle.toULong())
        }
    }

    fun detachPresentationView(handle: Long) {
        synchronized(surfaceLock) {
            if (!attachedViews.remove(handle)) return
            if (viewHandle == handle) {
                val replacement = attachedViews.lastOrNull() ?: 0L
                active?.setPresentationView(replacement.toULong())
                viewHandle = replacement
            }
        }
    }

    fun pollDecodedFrame(native: uniffi.lumina_ffi.SunshineConnection): Pair<uniffi.lumina_ffi.LuminaVideoFrame?, Boolean> {
        val before = synchronized(surfaceLock) { viewHandle.takeIf { active === native } ?: 0L }
        // Native setPresentationView waits for an in-flight decode before a
        // view can be destroyed. Holding the JVM lock during the whole poll
        // would instead block the UI on network and decoder work.
        val frame = native.pollDecodedFrame()
        val attached = synchronized(surfaceLock) { active === native && before != 0L && viewHandle == before }
        return frame to attached
    }

    fun captureScreenshot(): SunshineScreenshot? = synchronized(surfaceLock) {
        active?.captureScreenshotFrame()?.let { frame ->
            SunshineScreenshot(frame.width.toInt(), frame.height.toInt(), frame.data, frame.stride.toInt())
        }
    }

    fun release(native: uniffi.lumina_ffi.SunshineConnection) {
        synchronized(surfaceLock) {
            if (active === native) {
                native.setPresentationView(0uL)
                active = null
            }
        }
    }

    override suspend fun open(request: SunshineStreamRequest, surface: Unit): SunshineSessionConnection {
        ensureSunshineNative()
        return try {
            val native = uniffi.lumina_ffi.SunshineConnection.open(
                request.host,
                request.identityJson,
                request.codec,
                request.width.toUInt(),
                request.height.toUInt(),
                request.fps.toUInt(),
                request.bitrateKbps.toUInt(),
            )
            synchronized(surfaceLock) {
                active = native
                native.setPresentationView(viewHandle.toULong())
            }
            DesktopSunshineSessionConnection(native, this)
        } catch (_: uniffi.lumina_ffi.SunshineException.HostBusy) {
            throw SunshineHostBusyException()
        }
    }
}

private class DesktopSunshineSessionConnection(
    private val native: uniffi.lumina_ffi.SunshineConnection,
    private val backend: DesktopSunshineSessionBackend,
) : SunshineSessionConnection {
    private val audioPlayer = RemoteAudioPlayer()
    private val audioBuffer = SunshineAudioJitterBuffer()
    private var closed = false
    private val diagnosticsEnabled = System.getenv("LUMINA_SUNSHINE_DIAGNOSTICS") == "1"
    private var lastDiagnosticAt = System.nanoTime()
    private var decodedFrames = 0L

    override fun audioHealth(): SunshineAudioHealth {
        val playback = audioPlayer.diagnostics()
        val transport = native.mediaQueueStats()
        return SunshineAudioHealth(
            available = playback.available,
            transportDrops = transport.audioDroppedPackets.toLong(),
            opusPackets = transport.audioOpusPackets.toLong(),
            fecPackets = transport.audioFecPackets.toLong(),
            recoveredPackets = transport.audioRecoveredPackets.toLong(),
            malformedPackets = transport.audioMalformedPackets.toLong(),
            jitterDrops = audioBuffer.stats().droppedPackets,
            playbackDrops = playback.droppedBuffers,
            sinkFailures = playback.sinkFailures,
            error = playback.error,
        )
    }

    override suspend fun poll(): SunshineDecodedFrame? {
        check(!closed) { "Sunshine connection is closed" }

        // Keep audio bounded alongside video. The desktop player owns its own
        // bounded PCM queue and opens the platform line lazily on first audio.
        repeat(MAX_AUDIO_PACKETS_PER_POLL) {
            val audio = native.pollAudio() ?: return@repeat
            audioBuffer.offer(
                SunshineAudioPacket(
                    sequence = audio.sequence.toInt(),
                    rtpTimestamp = audio.rtpTimestamp.toLong(),
                    sampleRate = audio.sampleRate.toInt(),
                    channels = audio.channels.toInt(),
                    pcmS16le = audio.pcmS16le,
                ),
            )
        }
        audioBuffer.drain(System.nanoTime() / 1_000L).forEach { audio ->
            audioPlayer.playPcm(audio.pcmS16le, audio.sampleRate, audio.channels)
        }

        val (frame, nativeViewAttached) = try {
            backend.pollDecodedFrame(native)
        } catch (_: uniffi.lumina_ffi.SunshineException.VideoStalled) {
            logHealth(force = true)
            throw SunshineSessionFailure(SunshineSessionDiagnosticCode.VIDEO_STALLED)
        }
        if (frame != null) decodedFrames++
        logHealth()
        frame ?: return null
        return SunshineDecodedFrame(
            width = frame.width.toInt(),
            height = frame.height.toInt(),
            decodedCount = 1,
            rgba = frame.data.takeIf { it.isNotEmpty() },
            stride = frame.stride.toInt(),
            nativePresentationFallback = nativeViewAttached && frame.data.isNotEmpty(),
        )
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

    private fun logHealth(force: Boolean = false) {
        if (!diagnosticsEnabled) return
        val now = System.nanoTime()
        if (!force && now - lastDiagnosticAt < 1_000_000_000L) return
        lastDiagnosticAt = now
        val stats = runCatching { native.mediaQueueStats() }.getOrNull() ?: return
        LuminaLog.info(
            "SunshineStream",
            "LUMINA_SUNSHINE_HEALTH decoded=$decodedFrames " +
                "received=${stats.videoDatagramsReceived} authFailures=${stats.videoAuthenticationFailures} " +
                "reassemblyLosses=${stats.videoReassemblyLossEvents} assembled=${stats.videoAssembledFrames} " +
                "delivered=${stats.videoDeliveredFrames} queueDrops=${stats.videoDroppedFrames} " +
                "audioOpus=${stats.audioOpusPackets} audioFec=${stats.audioFecPackets} audioRecovered=${stats.audioRecoveredPackets} " +
                "audioMalformed=${stats.audioMalformedPackets} audioDrops=${stats.audioDroppedPackets} " +
                "jitterDrops=${audioBuffer.stats().droppedPackets} " +
                "playerDrops=${audioPlayer.diagnostics().droppedBuffers} sinkFailures=${audioPlayer.diagnostics().sinkFailures}",
        )
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        backend.release(native)
        audioBuffer.reset()
        audioPlayer.stop()
        runCatching { native.stop() }
        runCatching { native.destroy() }
    }

    private companion object {
        const val MAX_AUDIO_PACKETS_PER_POLL = 16
    }
}

private val sunshineNativeReady by lazy {
    NativeLibraryLoader.ensureLoaded()
    true
}

private fun ensureSunshineNative() {
    check(sunshineNativeReady)
}
