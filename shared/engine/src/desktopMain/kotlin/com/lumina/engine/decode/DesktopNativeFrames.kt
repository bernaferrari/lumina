package com.lumina.engine.decode

import com.lumina.engine.rust.NativeLibraryLoader
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.LongByReference

/** Metadata belongs to the exact retained pixels copied, not a frame notice. */
data class NativePixelCopy(val timestampUs: Long)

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

    /** Each renderer/reader owns its small metadata slot; full-frame memory stays native. */
    fun reader(): Reader = Reader(native)

    /** Confine one instance to the same caller that owns the destination allocation. */
    class Reader internal constructor(private val native: NativeFramesLib) {
        private val actualTimestamp = LongByReference()

        /** The destination is borrowed for one copy; failed copies return no metadata. */
        fun copy(generation: Long, width: Int, height: Int, minimumTimestampUs: Long, destination: Long, capacity: Long): NativePixelCopy? {
            if (generation <= 0 || width <= 0 || height <= 0 || destination == 0L || capacity <= 0) return null
            if (native.lumina_frames_copy_with_timestamp(
                    generation,
                    width,
                    height,
                    minimumTimestampUs,
                    Pointer(destination),
                    capacity,
                    actualTimestamp,
                ) != 1
            ) {
                return null
            }
            return NativePixelCopy(actualTimestamp.value)
        }
    }
}

internal interface NativeFramesLib : Library {
    fun lumina_frames_enable(generation: Long): Int
    fun lumina_frames_copy_with_timestamp(
        generation: Long,
        width: Int,
        height: Int,
        minimumTimestampUs: Long,
        destination: Pointer,
        capacity: Long,
        actualTimestamp: LongByReference,
    ): Int
}
