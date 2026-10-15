package com.lumina.ui.platform

import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.VideoFrame

expect class SessionRecorder() {
    fun start(sessionId: String)

    fun recordVideoFrame(frame: VideoFrame)

    fun recordAudioFrame(frame: AudioFrame)

    /** The bounded capture is complete; remains true until the next start. */
    fun reachedSizeLimit(): Boolean

    fun stop(): String?
}

/** Serializes recorder I/O independently from video-frame publication. */
internal expect class SessionRecorderLock() {
    fun <T> withLock(block: () -> T): T
}
