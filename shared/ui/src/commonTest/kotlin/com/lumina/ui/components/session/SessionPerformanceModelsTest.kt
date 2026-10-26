package com.lumina.ui.components.session

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.lumina.domain.model.StreamMetrics
import com.lumina.engine.protocol.DesktopCompanionStreamPerformance
import com.lumina.ui.res.Res
import com.lumina.ui.res.sui_perf_computer_encoding_over_budget
import com.lumina.ui.res.sui_perf_device_video_queue_full
import com.lumina.ui.res.sui_perf_network_packet_loss
import com.lumina.ui.res.sui_perf_network_round_trip_high
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionPerformanceModelsTest {
    private fun host(encodeUs: Long = 10_000) = DesktopCompanionStreamPerformance(
        mode = "cpu", generation = 1, width = 1920, height = 1080, fps = 60, bitrateKbps = 8_000,
        elapsedUs = 1_000_000, encodedFrames = 1, encodedBytes = 10_000, encodeTimeUs = encodeUs,
    )

    @Test fun idleHeartbeatIsRepresentedAsIdleInsteadOfPoorFrameRate() {
        val sample = sessionPerformanceSample(500, StreamMetrics(fps = 1.0, desktopIdleHealthy = true), null)
        assertTrue(sample.desktopIdle)
        assertNull(sample.fps)
        assertTrue(sample.observations().isEmpty())
    }

    @Test fun defaultsAndIdleStatementsNeverInventHealthyMeasurements() {
        for (metrics in listOf(StreamMetrics(), StreamMetrics(fps = 60.0, latencyMs = 4.0, desktopIdleHealthy = true))) {
            val sample = sessionPerformanceSample(0, metrics, null)
            assertNull(sample.fps)
            assertNull(sample.roundTripMs)
            assertNull(sample.frameAgeMs)
            assertNull(sample.packetLoss, "Zero loss means no measurement at the native seam")
            assertTrue(sample.observations().isEmpty())
        }
    }

    @Test fun invalidReadingsAndFailedHostReportsRemainUnavailable() {
        val sample = sessionPerformanceSample(
            0,
            StreamMetrics(fps = Double.NaN, presentedFps = Double.POSITIVE_INFINITY, latencyMs = -1.0, frameAgeMs = Double.NaN),
            host().copy(error = "raw error"),
        )
        assertNull(sample.fps)
        assertNull(sample.roundTripMs)
        assertNull(sample.frameAgeMs)
        assertNull(sample.encodeMs)
        assertTrue(sample.observations().isEmpty())
    }

    @Test fun stageMeasurementsAndPressureEvidenceStaySeparate() {
        val sample = sessionPerformanceSample(
            500,
            StreamMetrics(
                fps = 60.0,
                deliveredFps = 55.0,
                presentedFps = 45.0,
                latencyMs = 90.0,
                frameAgeMs = 140.0,
                packetLoss = .01,
                queueDepth = 2,
                queueCapacity = 2,
            ),
            host(20_000),
        )
        assertEquals(45.0, sample.fps)
        assertTrue(sample.presented)
        assertEquals(90.0, sample.roundTripMs)
        assertEquals(140.0, sample.frameAgeMs)
        assertEquals(20.0, sample.encodeMs)
        // Each names where the time goes (network, computer, device); none blames a click.
        assertEquals(
            listOf(
                Res.string.sui_perf_network_round_trip_high,
                Res.string.sui_perf_network_packet_loss,
                Res.string.sui_perf_computer_encoding_over_budget,
                Res.string.sui_perf_device_video_queue_full,
            ),
            sample.observations(),
        )
    }

    @Test fun quietOrSparseFramesAreNotADegradedConnection() {
        val sample = sessionPerformanceSample(500, StreamMetrics(fps = 1.0, latencyMs = 5.0), host())
        assertFalse(sample.presented)
        assertEquals(1.0, sample.fps)
        assertTrue(sample.observations().isEmpty(), "Low session-average FPS alone cannot distinguish a static desktop from a limit")
    }

    @Test fun historyIsBoundedAndPreservesGapsAndReplacementTimestamps() {
        var history = emptyList<SessionPerformanceSample>()
        repeat(500) { index -> history = appendPerformanceSample(history, SessionPerformanceSample(index * 500L, fps = index.toDouble())) }
        assertEquals(60, history.size)
        assertEquals(29_500L, history.last().timeMs - history.first().timeMs)
        history = appendPerformanceSample(history, SessionPerformanceSample(history.last().timeMs))
        assertEquals(60, history.size)
        assertNull(history.last().fps, "A missing sample must be a gap, not the previous value")
        history = appendPerformanceSample(history, SessionPerformanceSample(1_000_000))
        assertEquals(1, history.size, "Background gaps must not retain out-of-window readings")
    }

    @Test fun everyEdgeAndCornerIsReachableAndConstrained() {
        val viewport = IntSize(800, 500)
        val panel = IntSize(280, 240)
        for (placement in PerformanceOverlayPlacement.entries) {
            val offset = performanceOverlayPosition(placement, viewport, panel, 8)
            assertTrue(offset.x >= 8 && offset.y >= 8)
            assertTrue(offset.x + panel.width <= viewport.width - 8)
            assertTrue(offset.y + panel.height <= viewport.height - 8)
            assertEquals(placement, nearestPerformancePlacement(offset, viewport, panel, 8))
        }
        assertEquals(IntOffset.Zero, clampPerformancePosition(IntOffset(-500, 500), IntSize(80, 80), IntSize(80, 80)))
        assertEquals(
            IntOffset.Zero,
            performanceOverlayPosition(PerformanceOverlayPlacement.BottomRight, IntSize(80, 80), IntSize(80, 80), 8),
        )
    }
}
