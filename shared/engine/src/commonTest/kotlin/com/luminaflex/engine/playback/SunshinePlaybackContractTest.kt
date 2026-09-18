package com.luminaflex.engine.playback

import com.luminaflex.domain.model.VideoCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SunshinePlaybackContractTest {
    @Test
    fun codecSelectionUsesMutualIntersectionAndReportsViewerFallback() {
        val selection = selectSunshineCodec(
            hostEncoders = setOf(VideoCodec.AV1, VideoCodec.H264),
            viewerDecoders = setOf(VideoCodec.H264),
            preferredCodec = VideoCodec.AV1,
        )

        assertEquals(VideoCodec.H264, selection.selectedCodec)
        assertEquals(listOf(VideoCodec.H264), selection.mutualCodecs)
        val fallback = assertIs<SunshineCodecSelectionReason.Fallback>(selection.reason)
        assertEquals(VideoCodec.AV1, fallback.preferredCodec)
        assertEquals(setOf(SunshineCodecCapabilitySide.VIEWER_DECODER), fallback.unsupportedBy)
    }

    @Test
    fun codecMismatchIsExplicitAndNeverRelabeled() {
        val selection = selectSunshineCodec(
            hostEncoders = setOf(VideoCodec.AV1),
            viewerDecoders = setOf(VideoCodec.H265),
        )

        assertEquals(null, selection.selectedCodec)
        assertTrue(selection.mutualCodecs.isEmpty())
        assertIs<SunshineCodecSelectionReason.NoCommonCodec>(selection.reason)
    }

    @Test
    fun queueStaysWithinCountAndAgeBounds() {
        val queue = SunshineFrameBackpressureQueue(SunshineFrameQueueBounds(maxCount = 2, maxAgeMs = 100))
        val first = SunshinePlaybackFrame(sequence = 1, captureTimestampUs = 1_000)
        val second = SunshinePlaybackFrame(sequence = 2, captureTimestampUs = 2_000)
        val third = SunshinePlaybackFrame(sequence = 3, captureTimestampUs = 3_000)

        queue.offer(first, nowMs = 0)
        queue.offer(second, nowMs = 50)
        val offer = queue.offer(third, nowMs = 60)
        assertTrue(offer.accepted)
        assertEquals(1, offer.evictedFrames)
        assertEquals(2, offer.snapshot.queuedCount)
        assertEquals(10, offer.snapshot.oldestAgeMs)
        assertEquals(listOf(2L, 3L), listOf(queue.poll(60)!!.frame.sequence, queue.poll(60)!!.frame.sequence))

        queue.offer(first, nowMs = 100)
        assertEquals(0, queue.snapshot(201).queuedCount)
        assertEquals(2, queue.snapshot(201).droppedFrames)
    }

    @Test
    fun keyframeRequestsAreRateLimitedUntilTheCadenceWindowExpires() {
        val gate = SunshineKeyframeRequestGate(SunshineKeyframeRequestPolicy(minimumIntervalMs = 1_000))

        assertTrue(gate.tryRequest(0))
        assertFalse(gate.tryRequest(999))
        assertTrue(gate.tryRequest(1_000))
        gate.reset()
        assertTrue(gate.tryRequest(1_001))
    }

    @Test
    fun stageCountersRemainIndependent() {
        val counters = SunshinePlaybackCounters()
            .recordDelivered(3)
            .recordDecoded(2)
            .recordPresented()

        assertEquals(3, counters.deliveredFrames)
        assertEquals(2, counters.decodedFrames)
        assertEquals(1, counters.presentedFrames)
    }
}
