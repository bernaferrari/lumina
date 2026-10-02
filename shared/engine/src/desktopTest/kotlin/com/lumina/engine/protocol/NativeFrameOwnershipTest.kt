package com.lumina.engine.protocol

import com.lumina.engine.rust.RustVideoFrame
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class NativeFrameOwnershipTest {
    @Test
    fun frameChannelPreservesNativeSurfaceOwner() = runBlocking {
        val channels = RustStreamChannels()
        val received = async(start = CoroutineStart.UNDISPATCHED) { channels.videoFrames.first() }
        channels.emitFrame(RustVideoFrame(1920, 1080, 7L, byteArrayOf(), 7680, nativeSessionGeneration = 42L))
        assertEquals(42L, received.await().nativeSessionGeneration)
    }

    @Test
    fun replacementSessionWithSameFrameTimestampIsNotConflated() {
        val first = VideoFrame(1920, 1080, 7L, byteArrayOf(), 7680, nativeSessionGeneration = 41L)
        val replacement = first.copy(nativeSessionGeneration = 42L)
        assertNotEquals(first, replacement)
    }
}
