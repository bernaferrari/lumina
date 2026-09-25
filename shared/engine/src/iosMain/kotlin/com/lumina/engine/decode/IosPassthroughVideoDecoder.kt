package com.lumina.engine.decode

import com.lumina.engine.rust.RustVideoFrame

/** Decode runs in Swift — Kotlin never sees raw packets on iOS. */
internal class IosPassthroughVideoDecoder : PlatformVideoDecoder {
    override fun decode(packet: EncodedVideoPacket): RustVideoFrame? = null

    override fun release() = Unit
}
