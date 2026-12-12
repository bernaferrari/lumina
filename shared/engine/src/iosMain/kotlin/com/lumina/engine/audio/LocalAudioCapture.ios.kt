@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.lumina.engine.audio

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaFfiBridge
import lumina_ffi.LuminaMicCaptureDelegateProtocol
import lumina_ffi.startLocalMicCaptureWithSampleRate
import lumina_ffi.stopLocalMicCapture
import platform.Foundation.NSData
import platform.darwin.NSObject
import platform.posix.memcpy

actual class LocalAudioCapture actual constructor() {
    private val bridge = LuminaFfiBridge.shared()
    private var delegate: NSObject? = null

    actual fun start(sampleRate: Int, channels: Int, onPcm: (ByteArray) -> Unit) {
        stop()
        val handler =
            object : NSObject(), LuminaMicCaptureDelegateProtocol {
                override fun onMicPcmWithSamples(samples: NSData) {
                    onPcm(samples.toByteArray())
                }
            }
        delegate = handler
        bridge.startLocalMicCaptureWithSampleRate(
            sampleRate.toUInt(),
            channels.toUByte(),
            delegate = handler,
        )
    }

    actual fun stop() {
        bridge.stopLocalMicCapture()
        delegate = null
    }
}

private fun NSData.toByteArray(): ByteArray {
    val length = this.length.toInt()
    if (length == 0) return ByteArray(0)
    return ByteArray(length).also { bytes ->
        bytes.usePinned { pinned ->
            memcpy(pinned.addressOf(0), this.bytes, length.toULong())
        }
    }
}
