package com.lumina.ui.platform

import com.lumina.engine.platform.resolveUploadStagingDirectory
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.VideoFrame

actual class SessionRecorder actual constructor() {
    private val storage = SessionRecorderStorage("${resolveUploadStagingDirectory()}/recordings")

    actual fun start(sessionId: String) = storage.start(sessionId)

    actual fun recordVideoFrame(frame: VideoFrame) = storage.recordVideoFrame(frame)

    actual fun recordAudioFrame(frame: AudioFrame) = storage.recordAudioFrame(frame)

    actual fun reachedSizeLimit(): Boolean = storage.reachedSizeLimit()

    actual fun stop(): String? = storage.stop()
}

internal actual class SessionRecorderLock actual constructor() {
    actual fun <T> withLock(block: () -> T): T = synchronized(this, block)
}
