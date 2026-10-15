package com.lumina.ui.platform

import com.lumina.engine.decode.DesktopNativeFrames
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.VideoFrame
import com.sun.jna.Memory
import com.sun.jna.Pointer
import java.io.File

actual class SessionRecorder actual constructor() {
    private val baseDirectory = File(
        System.getProperty("user.home"),
        ".lumina/recordings",
    ).absolutePath
    private val storage = SessionRecorderStorage(baseDirectory)
    private val nativePixels by lazy { DesktopNativeFrames.reader() }

    actual fun start(sessionId: String) = storage.start(sessionId)

    actual fun recordVideoFrame(frame: VideoFrame) {
        val recorded = materializeDesktopRecordingFrame(frame) { notice, destination, capacity ->
            nativePixels.copy(
                notice.nativeSessionGeneration,
                notice.width,
                notice.height,
                notice.timestampUs,
                Pointer.nativeValue(destination),
                capacity,
            )?.timestampUs
        } ?: return
        storage.recordVideoFrame(recorded)
    }

    actual fun recordAudioFrame(frame: AudioFrame) = storage.recordAudioFrame(frame)

    actual fun reachedSizeLimit(): Boolean = storage.reachedSizeLimit()

    actual fun stop(): String? = storage.stop()
}

internal actual class SessionRecorderLock actual constructor() {
    actual fun <T> withLock(block: () -> T): T = synchronized(this, block)
}

/** Only recording materializes zero-copy notices; normal live rendering keeps its native path. */
internal fun materializeDesktopRecordingFrame(frame: VideoFrame, copyPixels: (VideoFrame, Pointer, Long) -> Long?): VideoFrame? {
    if (!frame.isDecodedPicture) return null
    if (frame.data.isNotEmpty()) return frame
    if (frame.nativeSessionGeneration <= 0 || frame.width !in 1..16_384 || frame.height !in 1..16_384) return null
    val capacity = frame.width.toLong() * frame.height * 4
    require(capacity in 1..64L * 1024 * 1024) { "Recording frame is too large" }
    return Memory(capacity).use { pixels ->
        val timestamp = copyPixels(frame, pixels, capacity) ?: return null
        frame.copy(
            timestampUs = timestamp,
            data = pixels.getByteArray(0, capacity.toInt()),
            stride = frame.width * 4,
            format = com.lumina.engine.protocol.PixelFormat.RGBA,
        )
    }
}
