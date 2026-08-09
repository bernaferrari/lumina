package com.luminaflex.engine.audio

expect class LocalAudioCapture() {
    fun start(sampleRate: Int, channels: Int, onPcm: (ByteArray) -> Unit)

    fun stop()
}
