package com.lumina.ui.platform

import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.VideoFrame
import java.io.File

actual class SessionRecorder actual constructor() {
    private val baseDirectory = File(
        System.getProperty("user.home"),
        ".lumina/recordings",
    ).absolutePath
    private val storage = SessionRecorderStorage(baseDirectory)

    actual fun start(sessionId: String) = storage.start(sessionId)

    actual fun recordVideoFrame(frame: VideoFrame) = storage.recordVideoFrame(frame)

    actual fun recordAudioFrame(frame: AudioFrame) = storage.recordAudioFrame(frame)

    actual fun stop(): String? = storage.stop()
}
