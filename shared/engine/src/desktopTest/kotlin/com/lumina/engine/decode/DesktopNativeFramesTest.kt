package com.lumina.engine.decode

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.LongByReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopNativeFramesTest {
    @Test
    fun readerReturnsCopiedTimestampIncludingZeroAndIgnoresFailedOutput() {
        var result = 1
        var copiedTimestamp = 42L
        var calls = 0
        val api = object : NativeFramesLib {
            override fun lumina_frames_enable(generation: Long) = 1

            override fun lumina_frames_copy_with_timestamp(
                generation: Long,
                width: Int,
                height: Int,
                minimumTimestampUs: Long,
                destination: Pointer,
                capacity: Long,
                actualTimestamp: LongByReference,
            ): Int {
                calls++
                assertEquals(7L, generation)
                assertEquals(2, width)
                assertEquals(2, height)
                assertEquals(41L, minimumTimestampUs)
                assertEquals(16L, capacity)
                actualTimestamp.value = copiedTimestamp
                if (result == 1) destination.setByte(0, copiedTimestamp.toByte())
                return result
            }
        }
        val reader = DesktopNativeFrames.Reader(api)
        Memory(16).use { pixels ->
            fun copy() = reader.copy(7, 2, 2, 41, Pointer.nativeValue(pixels), 16)
            assertEquals(NativePixelCopy(42), copy())
            assertEquals(42.toByte(), pixels.getByte(0))
            copiedTimestamp = 0
            assertEquals(NativePixelCopy(0), copy(), "Zero is valid metadata when native copy succeeds")
            result = 0
            copiedTimestamp = 99
            assertNull(copy(), "Failed copies must not publish a stale metadata slot")
            assertNull(reader.copy(0, 2, 2, 41, Pointer.nativeValue(pixels), 16))
            assertEquals(3, calls)
        }
    }
}
