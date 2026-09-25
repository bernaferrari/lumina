package com.lumina.ui.platform

import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.VideoFrame

expect class SessionRecorder() {
    fun start(sessionId: String)

    fun recordVideoFrame(frame: VideoFrame)

    fun recordAudioFrame(frame: AudioFrame)

    fun stop(): String?
}
