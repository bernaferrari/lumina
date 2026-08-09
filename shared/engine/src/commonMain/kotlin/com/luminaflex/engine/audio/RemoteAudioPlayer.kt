package com.luminaflex.engine.audio

expect class RemoteAudioPlayer() {
    fun start(sampleRate: Int, channels: Int)

    fun playPcm(samples: ByteArray, sampleRate: Int, channels: Int)

    fun stop()
}
