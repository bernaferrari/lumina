package com.lumina.engine.sunshine

import android.util.Log
import android.view.Surface
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.audio.RemoteAudioPlayer
import com.lumina.engine.audio.SunshineAudioJitterBuffer
import com.lumina.engine.audio.SunshineAudioPacket
import com.lumina.engine.decode.EncodedVideoPacket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

actual class SunshineStreamController actual constructor() {
    private val session = SunshineSession(AndroidSunshineSessionBackend())
    actual val state = session.state
    actual fun start(request: SunshineStreamRequest) = session.start(request)
    actual fun stop() = session.stop()
    actual fun sendInput(event: SunshineInputEvent): InputAdmission = session.sendInput(event)
    actual fun sendInputs(events: List<SunshineInputEvent>): InputAdmission = session.sendInputs(events)
    actual suspend fun sendInputsAwaitingDelivery(events: List<SunshineInputEvent>, onlySessionGeneration: Long): SunshineInputDelivery =
        session.sendInputsAwaitingDelivery(events, onlySessionGeneration)
    actual fun close() = session.close()
    fun attachSurface(output: Surface) {
        if (output.isValid) {
            registerSunshineSurface(output)
            session.attachSurface(output)
        }
    }
    fun detachSurface(output: Surface) {
        unregisterSunshineSurface(output)
        session.detachSurface(output)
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
    if (com.lumina.engine.decode.AndroidMediaCodecSupport.isDecoderAvailable(VideoCodec.AV1)) add("av1")
    if (com.lumina.engine.decode.AndroidMediaCodecSupport.isDecoderAvailable(VideoCodec.H265)) add("hevc")
    if (com.lumina.engine.decode.AndroidMediaCodecSupport.isDecoderAvailable(VideoCodec.H264)) add("h264")
}

actual fun sunshinePlaybackCapabilities(): Set<SunshinePlaybackCapability> = setOf(
    SunshinePlaybackCapability.VIDEO,
    SunshinePlaybackCapability.AUDIO,
)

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
        try {
            val native = uniffi.lumina_ffi.SunshineConnection.open(
                request.host,
                request.identityJson,
                request.codec,
                request.width.toUInt(),
                request.height.toUInt(),
                request.fps.toUInt(),
                request.bitrateKbps.toUInt(),
            )
            return AndroidSunshineSessionConnection(native, decoder, request)
        } catch (_: uniffi.lumina_ffi.SunshineException.HostBusy) {
            decoder.release()
            throw SunshineHostBusyException()
        } catch (error: Exception) {
            Log.e("LuminaSunshine", "Failed to open Sunshine stream (${request.codec})", error)
            decoder.release()
            throw error
        }
    }
}

private class AndroidSunshineSessionConnection(
    private val native: uniffi.lumina_ffi.SunshineConnection,
    private val decoder: SunshineSurfaceDecoder,
    private val request: SunshineStreamRequest,
) : SunshineSessionConnection {
    override val decoderName: String? get() = decoder.implementationName()
    private var closed = false
    private val audioPlayer = RemoteAudioPlayer()
    private val audioBuffer = SunshineAudioJitterBuffer()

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
        return try {
            // Audio is drained in the same bounded poll loop as video so a
            // slow platform consumer cannot accumulate native Opus packets or
            // allow audio latency to grow without limit. RemoteAudioPlayer
            // owns the platform queue and drops when its bounded queue is full.
            for (index in 0 until MAX_AUDIO_PACKETS_PER_POLL) {
                val audio = native.pollAudio() ?: break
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
            val packet = native.pollFrame()
            val rendered = if (packet == null) {
                decoder.drainPending()
            } else {
                decoder.decode(
                    EncodedVideoPacket(
                        packet.width.toInt(),
                        packet.height.toInt(),
                        packet.timestampUs.toLong(),
                        packet.keyframe,
                        packet.payload,
                    ),
                )
            }
            if (rendered > 0) {
                SunshineDecodedFrame(
                    packet?.width?.toInt() ?: request.width,
                    packet?.height?.toInt() ?: request.height,
                    rendered.toLong(),
                )
            } else {
                null
            }
        } catch (_: uniffi.lumina_ffi.SunshineException.VideoStalled) {
            throw SunshineSessionFailure(SunshineSessionDiagnosticCode.VIDEO_STALLED)
        } catch (error: Exception) {
            Log.e("LuminaSunshine", "Sunshine frame decode/poll failed", error)
            throw error
        }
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
        decoder.release()
    }

    private companion object {
        const val MAX_AUDIO_PACKETS_PER_POLL = 16
    }
}

private val sunshineNativeLoaded by lazy {
    System.setProperty("jna.nounpack", "true")
    System.loadLibrary("lumina_ffi")
    true
}
private fun ensureSunshineNative() {
    check(sunshineNativeLoaded)
}
