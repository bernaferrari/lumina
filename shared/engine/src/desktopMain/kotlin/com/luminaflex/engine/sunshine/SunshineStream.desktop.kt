package com.luminaflex.engine.sunshine

import com.luminaflex.engine.audio.RemoteAudioPlayer
import com.luminaflex.engine.audio.SunshineAudioJitterBuffer
import com.luminaflex.engine.audio.SunshineAudioPacket
import com.luminaflex.engine.rust.NativeLibraryLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

actual class SunshineStreamController actual constructor() {
    private val session = SunshineSession(DesktopSunshineSessionBackend())

    actual val state = session.state
    actual fun start(request: SunshineStreamRequest) = session.start(request)
    actual fun stop() = session.stop()
    actual fun sendInput(event: SunshineInputEvent) = session.sendInput(event)
    actual fun close() = session.close()
}

actual suspend fun SunshineStreamController.captureScreenshot(): SunshineScreenshot? = state.value.lastFrame

actual suspend fun sunshineGenerateClientIdentity(deviceName: String): String = withContext(Dispatchers.IO) {
    NativeLibraryLoader.ensureLoaded()
    uniffi.lumina_ffi.sunshineGenerateIdentity(deviceName)
}

actual suspend fun sunshinePairClient(host: String, pin: String, identityJson: String): String = withContext(Dispatchers.IO) {
    NativeLibraryLoader.ensureLoaded()
    uniffi.lumina_ffi.sunshinePair(host, pin, identityJson)
}

/**
 * The desktop fallback consumes Rust's bounded RGBA decoder. macOS also exposes
 * VideoToolbox-backed H.264/HEVC when the host offers those codecs; Linux and
 * Windows conservatively advertise AV1, the decoder guaranteed by this build.
 */
actual fun sunshineAvailableCodecs(): Set<String> = buildSet {
    add("av1")
    if (isMacOs) {
        add("h264")
        add("hevc")
    }
}

actual fun sunshinePlaybackCapabilities(): Set<SunshinePlaybackCapability> = setOf(
    SunshinePlaybackCapability.VIDEO,
    SunshinePlaybackCapability.AUDIO,
)

/** JVM adapter for the shared Sunshine lifecycle and native QUIC session. */
private class DesktopSunshineSessionBackend : SunshineSessionBackend<Unit> {
    override suspend fun open(request: SunshineStreamRequest, surface: Unit): SunshineSessionConnection {
        ensureSunshineNative()
        return try {
            DesktopSunshineSessionConnection(
                native = uniffi.lumina_ffi.SunshineConnection.open(
                    request.host,
                    request.identityJson,
                    request.codec,
                    request.width.toUInt(),
                    request.height.toUInt(),
                    request.fps.toUInt(),
                    request.bitrateKbps.toUInt(),
                ),
            )
        } catch (_: uniffi.lumina_ffi.SunshineException.HostBusy) {
            throw SunshineHostBusyException()
        }
    }
}

private class DesktopSunshineSessionConnection(
    private val native: uniffi.lumina_ffi.SunshineConnection,
) : SunshineSessionConnection {
    private val audioPlayer = RemoteAudioPlayer()
    private val audioBuffer = SunshineAudioJitterBuffer()
    private var closed = false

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

        val frame = native.pollDecodedFrame() ?: return null
        return SunshineDecodedFrame(
            width = frame.width.toInt(),
            height = frame.height.toInt(),
            decodedCount = 1,
            rgba = frame.data,
            stride = frame.stride.toInt(),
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

    override suspend fun close() {
        if (closed) return
        closed = true
        audioBuffer.reset()
        audioPlayer.stop()
        runCatching { native.stop() }
        runCatching { native.destroy() }
    }

    private companion object {
        const val MAX_AUDIO_PACKETS_PER_POLL = 4
    }
}

private val isMacOs: Boolean
    get() = System.getProperty("os.name").orEmpty().contains("Mac", ignoreCase = true)

private val sunshineNativeReady by lazy {
    NativeLibraryLoader.ensureLoaded()
    true
}

private fun ensureSunshineNative() {
    check(sunshineNativeReady)
}
