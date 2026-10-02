package com.lumina.engine.audio

expect class RemoteAudioPlayer() {
    fun start(sampleRate: Int, channels: Int)

    fun playPcm(samples: ByteArray, sampleRate: Int, channels: Int)

    fun diagnostics(): AudioPlaybackDiagnostics

    fun stop()
}

data class AudioPlaybackDiagnostics(
    val available: Boolean = true,
    val droppedBuffers: Long = 0,
    val sinkFailures: Long = 0,
    val error: String? = null,
)
