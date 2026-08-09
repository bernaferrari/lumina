@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.luminaflex.engine.audio

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaFfiBridge
import platform.Foundation.NSData
import platform.Foundation.create

@OptIn(ExperimentalForeignApi::class)
actual class RemoteAudioPlayer actual constructor() {
    private val bridge = LuminaFfiBridge.shared()

    actual fun start(sampleRate: Int, channels: Int) {
        bridge.startRemoteAudioPlaybackWithSampleRate(sampleRate.toUInt(), channels.toUByte())
    }

    actual fun playPcm(samples: ByteArray, sampleRate: Int, channels: Int) {
        bridge.playRemoteAudioWithSamples(
            samples.toNSData(),
            sampleRate.toUInt(),
            channels.toUByte(),
        )
    }

    actual fun stop() {
        bridge.stopRemoteAudioPlayback()
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.toNSData(): NSData = usePinned { pinned -> NSData.create(bytes = pinned.addressOf(0), length = size.toULong()) }
