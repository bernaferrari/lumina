package com.lumina.engine.platform

import com.lumina.domain.model.GliffProfile
import com.lumina.engine.rust.ffiJvmCall
import uniffi.lumina_ffi.NativeGliffSession

actual object GliffPlatform {
    actual fun probe(host: String, port: Int): GliffHostKey {
        val checkedPort = checkedGliffPort(port)
        val key = ffiJvmCall { uniffi.lumina_ffi.gliffProbe(host, checkedPort) }
        return GliffHostKey(key.algorithm, key.fingerprint)
    }

    actual fun open(profile: GliffProfile, password: String, width: Int, height: Int): GliffNativeConnection {
        val checkedPort = checkedGliffPort(profile.port)
        val checkedWidth = checkedGliffDimension(width)
        val checkedHeight = checkedGliffDimension(height)
        val session = ffiJvmCall {
            NativeGliffSession.open(
                profile.host,
                checkedPort,
                profile.username,
                password,
                profile.hostKeyAlgorithm,
                profile.hostKeyFingerprint,
                checkedWidth,
                checkedHeight,
                profile.softwareCapture,
            )
        }
        return object : GliffNativeConnection {
            override fun poll(): GliffNativeEvent? = ffiJvmCall { session.poll() }?.let {
                GliffNativeEvent(
                    it.kind, it.width.toInt(), it.height.toInt(), it.viewWidth.toInt(), it.viewHeight.toInt(),
                    it.scaleMilli.toInt(), it.frameId.toLong(), it.timestampUs.toLong(), it.keyframe, it.data,
                    it.x, it.y, it.hotX, it.hotY, it.visible, it.message,
                )
            }
            override fun key(code: Int, pressed: Boolean) = ffiJvmCall { session.key(code.toUInt(), pressed) }
            override fun pointer(x: Double, y: Double) = ffiJvmCall { session.pointer(x, y) }
            override fun button(button: Int, pressed: Boolean) = ffiJvmCall { session.button(button.toUInt(), pressed) }
            override fun scroll(horizontal: Boolean, value: Double) = ffiJvmCall { session.scroll(horizontal, value) }
            override fun acknowledge(frameId: Long, decodedAtMs: Long) =
                ffiJvmCall { session.acknowledge(frameId.toULong(), decodedAtMs.toULong()) }
            override fun requestKeyframe() = ffiJvmCall { session.requestKeyframe() }
            override fun clipboardText(text: String) = ffiJvmCall { session.clipboardText(text) }
            override fun clipboardImage(mime: String, data: ByteArray) = ffiJvmCall { session.clipboardImage(mime, data) }
            override fun close() {
                session.disconnect()
                session.destroy()
            }
        }
    }
}
