package com.lumina.engine.platform

import com.lumina.domain.model.GliffProfile

data class GliffHostKey(val algorithm: String, val fingerprint: String)

data class GliffNativeEvent(
    val kind: String,
    val width: Int,
    val height: Int,
    val viewWidth: Int,
    val viewHeight: Int,
    val scaleMilli: Int,
    val frameId: Long,
    val timestampUs: Long,
    val keyframe: Boolean,
    val data: ByteArray,
    val x: Double,
    val y: Double,
    val hotX: Int,
    val hotY: Int,
    val visible: Boolean,
    val message: String,
)

internal fun checkedGliffPort(port: Int): UShort {
    require(port in 1..65535) { "Gliff port must be in 1..65535" }
    return port.toUShort()
}

internal fun checkedGliffDimension(value: Int): UInt {
    require(value in 1..4096) { "Gliff dimensions must be in 1..4096" }
    return value.toUInt()
}

interface GliffNativeConnection {
    fun poll(): GliffNativeEvent?
    fun key(code: Int, pressed: Boolean)
    fun pointer(x: Double, y: Double)
    fun button(button: Int, pressed: Boolean)
    fun scroll(horizontal: Boolean, value: Double)
    fun acknowledge(frameId: Long, decodedAtMs: Long)
    fun requestKeyframe()
    fun clipboardText(text: String)
    fun clipboardImage(mime: String, data: ByteArray)
    fun close()
}

expect object GliffPlatform {
    fun probe(host: String, port: Int): GliffHostKey
    fun open(profile: GliffProfile, password: String, width: Int, height: Int): GliffNativeConnection
}
