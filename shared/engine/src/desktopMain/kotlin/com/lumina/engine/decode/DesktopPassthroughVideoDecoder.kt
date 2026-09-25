package com.lumina.engine.decode

import com.lumina.engine.rust.RustVideoFrame

/** Decode runs in Rust — macOS VT HW or dav1d/libvpx via [startFramePump]. */
internal class DesktopPassthroughVideoDecoder : PlatformVideoDecoder {
    override fun decode(packet: EncodedVideoPacket): RustVideoFrame? = null

    override fun release() = Unit
}
