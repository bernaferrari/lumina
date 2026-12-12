@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.engine.decode

import com.lumina.engine.quality.QualityLock
import com.lumina.engine.rust.RustVideoFrame
import com.lumina.engine.rust.toNSData
import lumina_ffi.LuminaGliffVideoDecoder
import lumina_ffi.LuminaGpuVideoView
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

internal class IosGliffVideoDecoder(
    nativeSessionGeneration: Long,
    onRecoveryNeeded: () -> Unit,
    onDecodedFrame: (RustVideoFrame) -> Unit,
) : PlatformVideoDecoder {
    private val recoveryNeeded = onRecoveryNeeded
    private val recoveryLock = QualityLock()
    private var lastRecovery: TimeSource.Monotonic.ValueTimeMark? = null
    private val native = LuminaGliffVideoDecoder(decoded = { width, height, timestampUs ->
        onDecodedFrame(
            RustVideoFrame(
                width = width.toInt(),
                height = height.toInt(),
                timestampUs = timestampUs.toLong(),
                data = byteArrayOf(),
                stride = 0,
            ),
        )
    })
    private val presentation = VideoDecoderSurface.register(
        nativeSessionGeneration,
        attach = { surface, _, _ -> native.attachView(surface as LuminaGpuVideoView) },
        detach = native::detachView,
    )

    override fun decode(packet: EncodedVideoPacket): RustVideoFrame? {
        val accepted = packet.width in 1..7680 &&
            packet.height in 1..4320 &&
            native.submit(
                packet.payload.toNSData(),
                width = packet.width.toUInt(),
                height = packet.height.toUInt(),
                timestampUs = packet.timestampUs.toULong(),
                keyframe = packet.keyframe,
            )
        if (!accepted) {
            val notify = recoveryLock.withLock {
                val last = lastRecovery
                if (last == null || last.elapsedNow() >= 500.milliseconds) {
                    lastRecovery = TimeSource.Monotonic.markNow()
                    true
                } else {
                    false
                }
            }
            if (notify) recoveryNeeded()
        }
        return null
    }

    override fun release() {
        presentation.close()
        native.releaseDecoder()
    }
}
