package com.luminaflex.engine.audio

actual class LocalAudioCapture actual constructor() {
    actual fun start(sampleRate: Int, channels: Int, onPcm: (ByteArray) -> Unit) = Unit
    actual fun stop() = Unit
}