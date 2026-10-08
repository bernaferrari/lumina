package com.lumina.engine.rust

import com.sun.jna.CallbackThreadInitializer
import com.sun.jna.Native
import uniffi.lumina_ffi.uniffiCallbackInterfaceAudioCallback
import uniffi.lumina_ffi.uniffiCallbackInterfaceCursorCallback
import uniffi.lumina_ffi.uniffiCallbackInterfaceEncodedPacketCallback
import uniffi.lumina_ffi.uniffiCallbackInterfaceFrameCallback
import uniffi.lumina_ffi.uniffiCallbackInterfaceMetricsCallback
import uniffi.lumina_ffi.uniffiCallbackInterfaceReceivedCatalogCallback

/** Configure the generated trampolines without modifying generated bindings. */
internal object NativeCallbackThreads {
    init {
        // Rust's bounded workers call these repeatedly. Keep their JVM attachment
        // until native thread exit, rather than creating a Java Thread per frame.
        // Daemon attachments cannot keep the application alive after shutdown.
        val policy = CallbackThreadInitializer(true, false, "Lumina native callback")
        listOf(
            uniffiCallbackInterfaceFrameCallback.onFrame,
            uniffiCallbackInterfaceEncodedPacketCallback.onPacket,
            uniffiCallbackInterfaceAudioCallback.onAudioFrame,
            uniffiCallbackInterfaceCursorCallback.onRemoteCursor,
            uniffiCallbackInterfaceMetricsCallback.onMetrics,
            uniffiCallbackInterfaceReceivedCatalogCallback.onReceivedFiles,
        ).forEach { Native.setCallbackThreadInitializer(it, policy) }
    }

    fun ensureConfigured() = Unit
}
