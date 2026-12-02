package com.lumina.ui.platform

import android.graphics.Bitmap
import com.lumina.engine.platform.resolveUploadStagingDirectory
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.VideoFrame
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

actual class SessionRecorder actual constructor() {
    private val storage = SessionRecorderStorage("${resolveUploadStagingDirectory()}/recordings", encodeJpeg = ::encodeRecordingFrame)

    actual fun start(sessionId: String) = storage.start(sessionId)

    actual fun recordVideoFrame(frame: VideoFrame) = storage.recordVideoFrame(frame)

    actual fun recordAudioFrame(frame: AudioFrame) = storage.recordAudioFrame(frame)

    actual fun reachedSizeLimit(): Boolean = storage.reachedSizeLimit()

    actual fun stop(): String? = storage.stop()
}

internal actual class SessionRecorderLock actual constructor() {
    actual fun <T> withLock(block: () -> T): T = synchronized(this, block)
}

private fun encodeRecordingFrame(width: Int, height: Int, rgba: ByteArray): ByteArray {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        bitmap.setHasAlpha(false)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
        return ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) { "Could not encode recording frame" }
            output.toByteArray()
        }
    } finally {
        bitmap.recycle()
    }
}
