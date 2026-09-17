package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec

/** Encoded bytes already have a codec; decoder discovery cannot renegotiate it. */
internal fun exactVideoDecoderMime(codec: VideoCodec, available: (String) -> Boolean): String {
    val mime = when (codec) {
        VideoCodec.AV1 -> "video/av01"
        VideoCodec.H265 -> "video/hevc"
        VideoCodec.H264 -> "video/avc"
        VideoCodec.VP8 -> "video/x-vnd.on2.vp8"
        VideoCodec.VP9 -> "video/x-vnd.on2.vp9"
    }
    check(available(mime)) { "This device cannot decode ${codec.name} video" }
    return mime
}
