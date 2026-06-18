package com.luminaflex.engine.decode

import com.luminaflex.engine.rust.RustVideoFrame
/** Decode runs in Rust (dav1d/libvpx) — desktop uses [startFramePump], not encoded packets. */
internal class DesktopPassthroughVideoDecoder : PlatformVideoDecoder {
    override fun decode(packet: EncodedVideoPacket): RustVideoFrame? = null

    override fun release() = Unit
}