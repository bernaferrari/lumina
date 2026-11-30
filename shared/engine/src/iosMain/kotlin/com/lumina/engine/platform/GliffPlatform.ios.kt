@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.engine.platform

import com.lumina.domain.model.GliffProfile
import com.lumina.engine.rust.IosFfiInterop
import com.lumina.engine.rust.toByteArray
import com.lumina.engine.rust.toNSData
import lumina_ffi.LuminaGliffConnection
import lumina_ffi.LuminaGliffEvent

private fun checkedPort(port: Int): UShort {
    require(port in 1..65535) { "Gliff port must be in 1..65535" }
    return port.toUShort()
}

private fun checkedDimension(value: Int): UInt {
    require(value in 1..4096) { "Gliff dimensions must be in 1..4096" }
    return value.toUInt()
}

private fun checkedInt(value: UInt): Int {
    require(value <= Int.MAX_VALUE.toUInt()) { "Gliff value exceeds Kotlin Int range" }
    return value.toInt()
}

private fun checkedLong(value: ULong): Long {
    require(value <= Long.MAX_VALUE.toULong()) { "Gliff value exceeds Kotlin Long range" }
    return value.toLong()
}

private fun LuminaGliffEvent.toNativeEvent(): GliffNativeEvent = GliffNativeEvent(
    kind = kind,
    width = checkedInt(width),
    height = checkedInt(height),
    viewWidth = checkedInt(viewWidth),
    viewHeight = checkedInt(viewHeight),
    scaleMilli = checkedInt(scaleMilli),
    frameId = checkedLong(frameId),
    timestampUs = checkedLong(timestampUs),
    keyframe = keyframe,
    data = data.toByteArray(),
    x = x,
    y = y,
    hotX = hotX,
    hotY = hotY,
    visible = visible,
    message = message,
)

actual object GliffPlatform {
    actual fun probe(host: String, port: Int): GliffHostKey {
        val result = IosFfiInterop.runResult("Probe Gliff host") { error ->
            LuminaGliffConnection.probeHost(host, checkedPort(port), error)
        }
        return GliffHostKey(
            algorithm = result["algorithm"] as? String ?: error("Gliff probe omitted the host-key algorithm"),
            fingerprint = result["fingerprint"] as? String ?: error("Gliff probe omitted the host-key fingerprint"),
        )
    }

    actual fun open(profile: GliffProfile, password: String, width: Int, height: Int): GliffNativeConnection {
        val native = IosFfiInterop.runResult("Open Gliff") { error ->
            LuminaGliffConnection.openHost(
                profile.host,
                checkedPort(profile.port),
                profile.username,
                password,
                profile.hostKeyAlgorithm,
                profile.hostKeyFingerprint,
                checkedDimension(width),
                checkedDimension(height),
                error,
            )
        }
        return object : GliffNativeConnection {
            override fun poll(): GliffNativeEvent? = IosFfiInterop.runOptional("Poll Gliff") { error ->
                native.pollWithError(error)?.toNativeEvent()
            }

            override fun key(code: Int, pressed: Boolean) {
                require(code >= 0) { "Gliff key code must be nonnegative" }
                IosFfiInterop.runBool("Send Gliff key") { native.key(code.toUInt(), pressed, it) }
            }

            override fun pointer(x: Double, y: Double) {
                IosFfiInterop.runBool("Send Gliff pointer") { native.pointerX(x, y, it) }
            }

            override fun button(button: Int, pressed: Boolean) {
                require(button >= 0) { "Gliff button must be nonnegative" }
                IosFfiInterop.runBool("Send Gliff button") { native.button(button.toUInt(), pressed, it) }
            }

            override fun scroll(horizontal: Boolean, value: Double) {
                IosFfiInterop.runBool("Send Gliff scroll") { native.scrollHorizontal(horizontal, value, it) }
            }

            override fun acknowledge(frameId: Long, decodedAtMs: Long) {
                require(frameId >= 0 && decodedAtMs >= 0) { "Gliff acknowledgement values must be nonnegative" }
                IosFfiInterop.runBool("Acknowledge Gliff frame") { native.acknowledge(frameId.toULong(), decodedAtMs.toULong(), it) }
            }

            override fun requestKeyframe() {
                IosFfiInterop.runBool("Request Gliff keyframe") { native.requestKeyframeWithError(it) }
            }

            override fun clipboardText(text: String) {
                IosFfiInterop.runBool("Send Gliff clipboard") { native.clipboardText(text, it) }
            }

            override fun clipboardImage(mime: String, data: ByteArray) {
                IosFfiInterop.runBool("Send Gliff clipboard image") { native.clipboardImage(mime, data.toNSData(), it) }
            }

            override fun close() = native.close()
        }
    }
}
