package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.engine.rust.RustVideoFrame

data class EncodedVideoPacket(
    val width: Int,
    val height: Int,
    val timestampUs: Long,
    val keyframe: Boolean,
    val payload: ByteArray,
)

/**
 * Platform hardware (or software) decoder for encoded Lumina video packets.
 * Implementations: Android MediaCodec, iOS VideoToolbox, desktop dav1d (future: VT/MF).
 */
interface PlatformVideoDecoder {
    fun decode(packet: EncodedVideoPacket): RustVideoFrame?

    fun release()
}

expect fun createPlatformVideoDecoder(preferredCodec: VideoCodec = VideoCodec.AV1): PlatformVideoDecoder