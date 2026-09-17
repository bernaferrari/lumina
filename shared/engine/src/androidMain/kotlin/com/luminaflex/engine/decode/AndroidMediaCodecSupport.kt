package com.luminaflex.engine.decode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.luminaflex.domain.model.VideoCodec

internal object AndroidMediaCodecSupport {
    // Match the initial Sunshine request so a device that supports the target
    // stream is not rejected merely because its decoder caps omit 1080p.
    private const val PROBE_WIDTH = 1280
    private const val PROBE_HEIGHT = 720
    private const val REALTIME_OPERATING_RATE = 120f

    fun findDecoderMime(preferred: VideoCodec): String {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        return exactVideoDecoderMime(preferred) { mime ->
            isMimeSupportedOnDevice(mime) &&
                codecList.findDecoderForFormat(
                    createLowLatencyDecodeFormat(mime, PROBE_WIDTH, PROBE_HEIGHT),
                ) != null
        }
    }

    fun isDecoderAvailable(codec: VideoCodec): Boolean = runCatching {
        val mime = mimeForCodec(codec) ?: return false
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        codecList.findDecoderForFormat(createLowLatencyDecodeFormat(mime, PROBE_WIDTH, PROBE_HEIGHT)) != null
    }.getOrDefault(false)

    fun findEncoderMime(preferred: VideoCodec): Pair<String, VideoCodec> {
        val candidates =
            when (preferred) {
                VideoCodec.H265 -> listOf(VideoCodec.H265, VideoCodec.H264, VideoCodec.AV1, VideoCodec.VP9)
                VideoCodec.H264 -> listOf(VideoCodec.H264, VideoCodec.H265, VideoCodec.AV1, VideoCodec.VP9)
                VideoCodec.AV1 -> listOf(VideoCodec.AV1, VideoCodec.H264, VideoCodec.VP9)
                VideoCodec.VP9 -> listOf(VideoCodec.VP9, VideoCodec.H264, VideoCodec.AV1)
                else -> listOf(VideoCodec.AV1, VideoCodec.H264, VideoCodec.VP9)
            }
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)

        for (candidate in candidates) {
            val mime = mimeForCodec(candidate) ?: continue
            val encoderName =
                codecList.findEncoderForFormat(
                    createLowLatencyEncodeFormat(mime, PROBE_WIDTH, PROBE_HEIGHT, 60, 12_000_000),
                ) ?: continue
            if (isHardwareAccelerated(codecList, encoderName)) {
                return mime to candidate
            }
        }

        for (candidate in candidates) {
            val mime = mimeForCodec(candidate) ?: continue
            if (codecList.findEncoderForFormat(
                    createLowLatencyEncodeFormat(mime, PROBE_WIDTH, PROBE_HEIGHT, 60, 12_000_000),
                ) != null
            ) {
                return mime to candidate
            }
        }

        return MediaFormat.MIMETYPE_VIDEO_VP9 to VideoCodec.VP9
    }

    fun createLowLatencyDecodeFormat(mimeType: String, width: Int, height: Int): MediaFormat =
        MediaFormat.createVideoFormat(mimeType, width, height).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            setFloat(MediaFormat.KEY_OPERATING_RATE, REALTIME_OPERATING_RATE)
        }

    fun createLowLatencyEncodeFormat(mimeType: String, width: Int, height: Int, fps: Int, bitrateBps: Int): MediaFormat =
        MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            setFloat(MediaFormat.KEY_OPERATING_RATE, fps.toFloat())
        }

    fun openDecoder(mimeType: String, width: Int, height: Int): MediaCodec {
        val format = createLowLatencyDecodeFormat(mimeType, width, height)
        val codecName = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
        return if (codecName != null) {
            MediaCodec.createByCodecName(codecName)
        } else {
            MediaCodec.createDecoderByType(mimeType)
        }
    }

    fun openEncoder(mimeType: String, width: Int, height: Int, fps: Int, bitrateBps: Int): MediaCodec {
        val format = createLowLatencyEncodeFormat(mimeType, width, height, fps, bitrateBps)
        val codecName = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
        return if (codecName != null) {
            MediaCodec.createByCodecName(codecName)
        } else {
            MediaCodec.createEncoderByType(mimeType)
        }
    }

    private fun mimeForCodec(codec: VideoCodec): String? = when (codec) {
        VideoCodec.AV1 ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaFormat.MIMETYPE_VIDEO_AV1
            } else {
                null
            }
        VideoCodec.VP9 -> MediaFormat.MIMETYPE_VIDEO_VP9
        VideoCodec.VP8 -> MediaFormat.MIMETYPE_VIDEO_VP8
        VideoCodec.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
        VideoCodec.H265 -> MediaFormat.MIMETYPE_VIDEO_HEVC
    }

    private fun isMimeSupportedOnDevice(mime: String): Boolean =
        !(mime == MediaFormat.MIMETYPE_VIDEO_AV1 && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)

    private fun isHardwareAccelerated(codecList: MediaCodecList, codecName: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return codecList.codecInfos
                .firstOrNull { it.name == codecName }
                ?.isHardwareAccelerated == true
        }
        return !codecName.startsWith("OMX.google.") &&
            !codecName.startsWith("c2.android.")
    }
}
