package com.lumina.ui.platform

import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.VideoFrame
import platform.Foundation.NSHomeDirectory

actual class SessionRecorder actual constructor() {
    // Recordings are user-visible exports: they stay under Documents even
    // though upload staging itself moved to Library/Caches.
    private val storage = SessionRecorderStorage("${NSHomeDirectory()}/Documents/upload-staging/recordings")

    actual fun start(sessionId: String) = storage.start(sessionId)

    actual fun recordVideoFrame(frame: VideoFrame) = storage.recordVideoFrame(frame)

    actual fun recordAudioFrame(frame: AudioFrame) = storage.recordAudioFrame(frame)

    actual fun stop(): String? = storage.stop()
}
