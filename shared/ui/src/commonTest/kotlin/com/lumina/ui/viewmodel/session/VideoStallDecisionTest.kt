package com.lumina.ui.viewmodel.session

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Truth table for the pure stall decision: a stall means the connection is
 * up, a video path was wanted, and NEITHER liveness signal (frames, or the
 * metrics heartbeat) has arrived within the threshold.
 */
class VideoStallDecisionTest {
    private val threshold = VIDEO_STALL_THRESHOLD_MS
    private val now = 100_000L

    @Test
    fun disconnectedIsNeverStalledEvenWithStaleSignals() {
        assertFalse(
            stallDecision(connected = false, videoWanted = true, lastFrameAtMs = 0L, lastMetricsAtMs = 0L, nowMs = now),
            "A disconnect already has honest states of its own",
        )
    }

    @Test
    fun unwantedVideoIsNeverStalled() {
        assertFalse(
            stallDecision(connected = true, videoWanted = false, lastFrameAtMs = 0L, lastMetricsAtMs = 0L, nowMs = now),
            "Video off/never started is a static state, not a stall",
        )
    }

    @Test
    fun freshFramesKeepTheStreamLive() {
        assertFalse(
            stallDecision(connected = true, videoWanted = true, lastFrameAtMs = now - 1_000, lastMetricsAtMs = 0L, nowMs = now),
        )
    }

    @Test
    fun metricsHeartbeatAloneIsLivenessForAQuietFramePath() {
        // Frames went stale past the threshold, but metrics keep ticking
        // (static desktop: the metrics pipeline still flows).
        assertFalse(
            stallDecision(
                connected = true,
                videoWanted = true,
                lastFrameAtMs = now - threshold - 1,
                lastMetricsAtMs = now - 1_000,
                nowMs = now,
            ),
            "Metrics-only liveness must not read as a stall",
        )
    }

    @Test
    fun bothSignalsStalePastTheThresholdIsAStall() {
        assertTrue(
            stallDecision(
                connected = true,
                videoWanted = true,
                lastFrameAtMs = now - threshold - 1,
                lastMetricsAtMs = now - threshold - 1,
                nowMs = now,
            ),
        )
    }

    @Test
    fun exactlyAtTheThresholdIsNotYetAStall() {
        // Strictly greater: the boundary tick stays quiet, the next one speaks.
        assertFalse(
            stallDecision(
                connected = true,
                videoWanted = true,
                lastFrameAtMs = now - threshold,
                lastMetricsAtMs = now - threshold,
                nowMs = now,
            ),
        )
    }

    @Test
    fun staleMetricsWithFreshFramesIsNotAStall() {
        assertFalse(
            stallDecision(
                connected = true,
                videoWanted = true,
                lastFrameAtMs = now - 500,
                lastMetricsAtMs = now - threshold - 1,
                nowMs = now,
            ),
        )
    }

    @Test
    fun aPathThatNeverSignaledIsStillConnectingNotStalled() {
        // 0 = never produced a signal; the watcher arms both timestamps at
        // stream start, so this can only mean "not armed yet".
        assertFalse(
            stallDecision(connected = true, videoWanted = true, lastFrameAtMs = 0L, lastMetricsAtMs = 0L, nowMs = now),
        )
    }

    @Test
    fun explicitThresholdIsHonored() {
        val lastSignal = now - 3_000
        assertTrue(
            stallDecision(
                connected = true,
                videoWanted = true,
                lastFrameAtMs = lastSignal,
                lastMetricsAtMs = lastSignal,
                nowMs = now,
                thresholdMs = 2_000,
            ),
        )
        assertFalse(
            stallDecision(
                connected = true,
                videoWanted = true,
                lastFrameAtMs = lastSignal,
                lastMetricsAtMs = lastSignal,
                nowMs = now,
                thresholdMs = 4_000,
            ),
        )
    }
}
