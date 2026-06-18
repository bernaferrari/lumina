package com.luminaflex.engine.audio

/**
 * iOS PCM playback is routed through AVAudioEngine in a follow-up; desktop/Android are live.
 */
actual class RemoteAudioPlayer actual constructor() {
    actual fun start(sampleRate: Int, channels: Int) = Unit
    actual fun playPcm(samples: ByteArray, sampleRate: Int, channels: Int) = Unit
    actual fun stop() = Unit
}