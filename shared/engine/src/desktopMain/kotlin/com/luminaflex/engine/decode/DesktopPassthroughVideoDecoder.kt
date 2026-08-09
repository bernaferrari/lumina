package com.luminaflex.engine.decode

import com.luminaflex.engine.rust.RustVideoFrame

/** Decode runs in Rust — macOS VT HW or dav1d/libvpx via [startFramePump]. */
internal class DesktopPassthroughVideoDecoder : PlatformVideoDecoder {
    override fun decode(packet: EncodedVideoPacket): RustVideoFrame? = null

    override fun release() = Unit
}
