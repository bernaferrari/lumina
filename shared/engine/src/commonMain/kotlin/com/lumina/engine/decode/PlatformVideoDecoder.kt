package com.lumina.engine.decode

import com.lumina.domain.model.VideoCodec
import com.lumina.engine.quality.QualityLock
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

internal typealias SurfaceDecoderFactory = (VideoCodec, Long, () -> Unit, (RustVideoFrame) -> Unit) -> PlatformVideoDecoder

internal object SurfaceDecoderOwners {
    private val lock = QualityLock()
    private var last = 0L
    fun next(): Long = lock.withLock {
        check(last < Long.MAX_VALUE) { "Surface decoder owner IDs exhausted" }
        ++last
    }
}

// A transport generation guards its callbacks; the display ID belongs to one decoder, even across stream reconfiguration.
internal fun createOwnedSurfaceDecoder(
    codec: VideoCodec,
    onRecoveryNeeded: () -> Unit,
    onDecodedFrame: (RustVideoFrame) -> Unit,
    factory: SurfaceDecoderFactory = ::createPlatformVideoDecoder,
): PlatformVideoDecoder {
    val id = SurfaceDecoderOwners.next()
    val decoder = factory(codec, id, onRecoveryNeeded) { frame -> onDecodedFrame(frame.copy(nativeSessionGeneration = id)) }
    return object : PlatformVideoDecoder {
        override fun decode(packet: EncodedVideoPacket) = decoder.decode(packet)?.copy(nativeSessionGeneration = id)
        override fun release() = decoder.release()
    }
}

expect fun createPlatformVideoDecoder(
    preferredCodec: VideoCodec,
    nativeSessionGeneration: Long,
    onRecoveryNeeded: () -> Unit = {},
    onDecodedFrame: (com.lumina.engine.rust.RustVideoFrame) -> Unit,
): PlatformVideoDecoder
