package com.lumina.engine.protocol

import com.lumina.engine.rust.RustVideoFrame
import com.lumina.engine.rust.VideoFrameKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class RustStreamChannelsFrameFreshnessTest {
    private fun frame(timestamp: Long) = RustVideoFrame(1, 1, timestamp, ByteArray(4), 4, 12)

    @Test
    fun slowDecodedFrameConsumerGetsTheNewestNoticeInsteadOfAStaleBacklog() = runBlocking {
        val channels = RustStreamChannels()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val received = async(start = CoroutineStart.UNDISPATCHED) {
            channels.videoFrames.onEach {
                if (it.timestampUs == 1L) {
                    entered.complete(Unit)
                    resume.await()
                }
            }.take(2).map { it.timestampUs }.toList()
        }
        channels.emitFrame(frame(1))
        entered.await()
        for (timestamp in 2L..4L) channels.emitFrame(frame(timestamp))
        resume.complete(Unit)
        assertEquals(listOf(1L, 4L), withTimeout(1000) { received.await() })
    }

    @Test
    fun lateSubscriberGetsTheStaticDesktopAndSessionResetClearsIt() = runBlocking {
        val channels = RustStreamChannels()
        channels.emitFrame(frame(1))
        channels.emitFrame(frame(2))
        assertEquals(2L, withTimeout(1000) { channels.videoFrames.first().timestampUs })
        channels.clearVideoFrames()
        assertEquals(emptyList(), channels.videoFrames.replayCache)
        channels.emitFrame(frame(3))
        assertEquals(3L, withTimeout(1000) { channels.videoFrames.first().timestampUs })
    }

    @Test
    fun lateSurfaceConfigurationCannotReplaceAnAlreadyDecodedPicture() {
        val channels = RustStreamChannels()
        val picture = frame(17_000)
        channels.emitFrame(picture)
        channels.emitFrame(picture.copy(timestampUs = 0, data = ByteArray(0), kind = VideoFrameKind.SurfaceConfiguration))
        assertEquals(17_000L, channels.videoFrames.replayCache.single().timestampUs)
        val resized = picture.copy(width = 2, height = 2, timestampUs = 0, data = ByteArray(0), kind = VideoFrameKind.SurfaceConfiguration)
        channels.emitFrame(resized)
        assertEquals(VideoFrameKind.SurfaceConfiguration, channels.videoFrames.replayCache.single().kind)
        channels.clearVideoFrames()
        channels.emitFrame(resized)
        assertEquals(2, channels.videoFrames.replayCache.single().width)
    }
}
