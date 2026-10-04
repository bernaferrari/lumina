package com.lumina.engine.decode

import android.view.Surface
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.rust.RustVideoFrame
import com.lumina.engine.rust.VideoFrameKind

/**
 * Hardware decode directly to a [Surface] (SurfaceView path) — zero-copy, no RGBA fallback.
 */
class AndroidSurfaceVideoDecoder(
    preferredCodec: VideoCodec,
    nativeSessionGeneration: Long,
    onDecodedFrame: (RustVideoFrame) -> Unit,
    onRecoveryNeeded: () -> Unit = {},
) : PlatformVideoDecoder {
    private val mimeType = AndroidMediaCodecSupport.findDecoderMime(preferredCodec)
    private val decoder =
        LowLatencyMediaCodecDecoder(
            mimeType,
            renderToSurface = true,
            onPresentedFrame = onDecodedFrame,
            onRecoveryNeeded = onRecoveryNeeded,
        )

    private val presentation = VideoDecoderSurface.register(
        nativeSessionGeneration,
        attach = { surface, _, _ -> attachSurface(surface as Surface) },
        detach = ::detachSurface,
    )

    private fun attachSurface(surface: Surface) {
        decoder.attachOutputSurface(surface)
    }

    private fun detachSurface() {
        decoder.detachOutputSurface()
    }

    override fun decode(packet: EncodedVideoPacket): RustVideoFrame? {
        if (!decoder.hasOutputSurface) {
            decoder.retainBootstrapKeyframe(packet)
            return RustVideoFrame(packet.width, packet.height, 0, ByteArray(0), 0, kind = VideoFrameKind.SurfaceConfiguration)
        }
        return decoder.decode(packet)
    }

    override fun release() {
        presentation.close()
        decoder.release()
    }
}
