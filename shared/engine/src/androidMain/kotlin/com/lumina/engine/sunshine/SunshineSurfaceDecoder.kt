package com.lumina.engine.sunshine

import android.media.MediaCodec
import android.os.SystemClock
import android.view.Surface
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.decode.AndroidMediaCodecSupport
import com.lumina.engine.decode.EncodedVideoPacket

/** All methods run serially in the controller's IO coroutine. No queued decode jobs. */
internal class SunshineSurfaceDecoder(codec: VideoCodec, private val surface: Surface) {
    private val mime = AndroidMediaCodecSupport.findDecoderMime(codec)
    private var decoder: MediaCodec? = null
    private var width = 0
    private var height = 0

    /** Returns output frames submitted to this surface, not received packet count. */
    fun decode(packet: EncodedVideoPacket): Int {
        check(surface.isValid) { "Video surface is unavailable" }
        if (decoder == null || width != packet.width || height != packet.height) {
            release()
            val created = AndroidMediaCodecSupport.openDecoder(mime, packet.width, packet.height)
            try {
                created.configure(
                    AndroidMediaCodecSupport.createLowLatencyDecodeFormat(mime, packet.width, packet.height),
                    surface,
                    null,
                    0,
                )
                created.start()
                decoder = created
                width = packet.width
                height = packet.height
            } catch (error: Exception) {
                created.release()
                throw error
            }
        }
        val active = checkNotNull(decoder)
        var frames = drain(active)
        val deadline = SystemClock.elapsedRealtime() + 1_000
        var input: Int
        do {
            check(surface.isValid) { "Video surface is unavailable" }
            check(SystemClock.elapsedRealtime() < deadline) { "Video decoder stopped accepting frames" }
            input = active.dequeueInputBuffer(10_000)
            if (input < 0) frames += drain(active)
        } while (input < 0)
        val buffer = checkNotNull(active.getInputBuffer(input))
        check(packet.payload.size <= buffer.capacity()) { "Encoded frame exceeds decoder capacity" }
        buffer.clear()
        buffer.put(packet.payload)
        active.queueInputBuffer(
            input,
            0,
            packet.payload.size,
            packet.timestampUs,
            if (packet.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
        )
        return frames + drain(active)
    }

    fun drainPending(): Int = decoder?.let(::drain) ?: 0

    fun implementationName(): String? = decoder?.name

    private fun drain(active: MediaCodec): Int {
        val info = MediaCodec.BufferInfo()
        var frames = 0
        while (true) {
            val index = active.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return frames
                index < 0 -> continue
                else -> {
                    // Surface decoders may report a zero-sized buffer; the output
                    // index still identifies a displayable frame, unlike codec config.
                    val render = surface.isValid &&
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                        !(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 && info.size == 0)
                    active.releaseOutputBuffer(index, render)
                    if (render) frames += 1
                }
            }
        }
    }

    fun release() {
        val previous = decoder
        decoder = null
        runCatching { previous?.stop() }
        runCatching { previous?.release() }
    }
}
