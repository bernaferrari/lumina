package com.lumina.ui.platform

import com.lumina.engine.platform.resolveUploadStagingDirectory
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.VideoFrame

actual class SessionRecorder actual constructor() {
    private val storage = SessionRecorderStorage("${resolveUploadStagingDirectory()}/recordings")

    actual fun start(sessionId: String) = storage.start(sessionId)

    actual fun recordVideoFrame(frame: VideoFrame) = storage.recordVideoFrame(frame)

    actual fun recordAudioFrame(frame: AudioFrame) = storage.recordAudioFrame(frame)

    actual fun stop(): String? = storage.stop()
}
