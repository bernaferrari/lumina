package com.luminaflex.ui.platform

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

actual fun exportSessionRecording(recordingDir: String): String? {
    val frames = SessionRecordingLrecReader.readVideoFrames(recordingDir) ?: return null
    val first = frames.first()
    val output = File(recordingDir, "session.mp4")
    val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    val format =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, first.width, first.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
    val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    codec.start()
    var trackIndex = -1
    var muxerStarted = false
    val bufferInfo = MediaCodec.BufferInfo()
    val fps = 30
    val frameDurationUs = 1_000_000L / fps
    frames.forEachIndexed { index, frame ->
        val bitmap = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(frame.rgba))
        val yuv = rgbaToNv21(bitmap)
        bitmap.recycle()
        val inputIndex = codec.dequeueInputBuffer(10_000)
        if (inputIndex >= 0) {
            val inputBuffer = codec.getInputBuffer(inputIndex) ?: return null
            inputBuffer.clear()
            inputBuffer.put(yuv)
            codec.queueInputBuffer(inputIndex, 0, yuv.size, index * frameDurationUs, 0)
        }
        drainEncoder(codec, muxer, bufferInfo, trackIndex, muxerStarted).let { (track, started) ->
            trackIndex = track
            muxerStarted = started
        }
    }
    val inputIndex = codec.dequeueInputBuffer(10_000)
    if (inputIndex >= 0) {
        codec.queueInputBuffer(inputIndex, 0, 0, frames.size * frameDurationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
    }
    drainEncoder(codec, muxer, bufferInfo, trackIndex, muxerStarted)
    codec.stop()
    codec.release()
    muxer.stop()
    muxer.release()
    return if (output.exists()) output.absolutePath else null
}

private data class MuxerState(val trackIndex: Int, val started: Boolean)

private fun drainEncoder(
    codec: MediaCodec,
    muxer: MediaMuxer,
    bufferInfo: MediaCodec.BufferInfo,
    trackIndex: Int,
    muxerStarted: Boolean,
): MuxerState {
    var track = trackIndex
    var started = muxerStarted
    while (true) {
        val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
        when {
            outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
            outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                if (!started) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    started = true
                }
            }
            outputIndex >= 0 -> {
                val encoded = codec.getOutputBuffer(outputIndex) ?: continue
                if (bufferInfo.size > 0 && started) {
                    encoded.position(bufferInfo.offset)
                    encoded.limit(bufferInfo.offset + bufferInfo.size)
                    muxer.writeSampleData(track, encoded, bufferInfo)
                }
                codec.releaseOutputBuffer(outputIndex, false)
                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
    }
    return MuxerState(track, started)
}

private fun rgbaToNv21(bitmap: Bitmap): ByteArray {
    val width = bitmap.width
    val height = bitmap.height
    val argb = IntArray(width * height)
    bitmap.getPixels(argb, 0, width, 0, 0, width, height)
    val yuv = ByteArray(width * height * 3 / 2)
    var yIndex = 0
    var uvIndex = width * height
    for (j in 0 until height) {
        for (i in 0 until width) {
            val color = argb[j * width + i]
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
            val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
            val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
            yuv[yIndex++] = y.coerceIn(0, 255).toByte()
            if (j % 2 == 0 && i % 2 == 0) {
                yuv[uvIndex++] = v.coerceIn(0, 255).toByte()
                yuv[uvIndex++] = u.coerceIn(0, 255).toByte()
            }
        }
    }
    return yuv
}
