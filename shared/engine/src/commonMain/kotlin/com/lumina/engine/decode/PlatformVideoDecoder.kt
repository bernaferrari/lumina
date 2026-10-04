package com.lumina.engine.decode

import com.lumina.domain.model.VideoCodec
import com.lumina.engine.rust.RustVideoFrame

data class EncodedVideoPacket(val width: Int, val height: Int, val timestampUs: Long, val keyframe: Boolean, val payload: ByteArray)

/**
 * Platform hardware (or software) decoder for encoded Lumina video packets.
 * Implementations: Android MediaCodec+Surface, iOS VideoToolbox/libvpx, desktop dav1d/libvpx.
 */
interface PlatformVideoDecoder {
    fun decode(packet: EncodedVideoPacket): RustVideoFrame?

    fun release()
}

expect fun createPlatformVideoDecoder(
    preferredCodec: VideoCodec,
    nativeSessionGeneration: Long,
    onRecoveryNeeded: () -> Unit = {},
    onDecodedFrame: (com.lumina.engine.rust.RustVideoFrame) -> Unit,
): PlatformVideoDecoder
