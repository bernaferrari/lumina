package com.luminaflex.ui.platform

import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.VideoFrame

expect class SessionRecorder() {
    fun start(sessionId: String)

    fun recordVideoFrame(frame: VideoFrame)

    fun recordAudioFrame(frame: AudioFrame)

    fun stop(): String?
}
