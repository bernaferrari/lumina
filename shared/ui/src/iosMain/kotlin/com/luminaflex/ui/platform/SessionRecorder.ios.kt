package com.luminaflex.ui.platform

import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.VideoFrame

actual class SessionRecorder actual constructor() {
    actual fun start(sessionId: String) = Unit
    actual fun recordVideoFrame(frame: VideoFrame) = Unit
    actual fun recordAudioFrame(frame: AudioFrame) = Unit
    actual fun stop(): String? = null
}