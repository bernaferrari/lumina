package com.lumina.engine.decode

import com.lumina.engine.rust.NativeLibraryLoader
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer

/** Session-owned frame transfer into Skia memory; no full-frame JVM arrays. */
object DesktopNativeFrames {
    private val native: NativeFramesLib by lazy {
        NativeLibraryLoader.ensureLoaded()
        Native.load("lumina_ffi", NativeFramesLib::class.java)
    }

    fun enable(generation: Long) {
        check(generation > 0 && native.lumina_frames_enable(generation) == 1) {
            "Native frame delivery requires an initialized viewer session"
        }
    }

    /** The destination belongs to the caller and is borrowed only for this call. */
    fun copy(generation: Long, width: Int, height: Int, timestampUs: Long, destination: Long, capacity: Long): Boolean {
        if (generation <= 0 || width <= 0 || height <= 0 || destination == 0L || capacity <= 0) return false
        return native.lumina_frames_copy(generation, width, height, timestampUs, Pointer(destination), capacity) == 1
    }
}

private interface NativeFramesLib : Library {
    fun lumina_frames_enable(generation: Long): Int
    fun lumina_frames_copy(generation: Long, width: Int, height: Int, timestampUs: Long, destination: Pointer, capacity: Long): Int
}
