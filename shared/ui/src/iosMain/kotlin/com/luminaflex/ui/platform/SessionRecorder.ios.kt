package com.luminaflex.ui.platform

import com.luminaflex.engine.platform.resolveUploadStagingDirectory
import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.VideoFrame

actual class SessionRecorder actual constructor() {
    private val storage = SessionRecorderStorage("${resolveUploadStagingDirectory()}/recordings")

    actual fun start(sessionId: String) = storage.start(sessionId)

    actual fun recordVideoFrame(frame: VideoFrame) = storage.recordVideoFrame(frame)

    actual fun recordAudioFrame(frame: AudioFrame) = storage.recordAudioFrame(frame)

    actual fun stop(): String? = storage.stop()
}
