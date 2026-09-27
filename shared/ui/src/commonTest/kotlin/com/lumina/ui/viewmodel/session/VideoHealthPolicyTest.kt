package com.lumina.ui.viewmodel.session

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Truth table for the pure video-health policy: three SEPARATE observations
 * (connection / media production / presentation progress) decide one of five
 * states. The two reviewer ambiguity rows are pinned first:
 *  - a static desktop (idle-healthy fresh, no frames) is IdleButHealthy,
 *    NOT an interruption;
 *  - a frozen picture with live metrics is Interrupted — metrics are not an
 *    input to the policy at all, so no metrics-rescues-picture path exists.
 */
class VideoHealthPolicyTest {
    private val now = 100_000L

    @Test
    fun staticDesktopWithFreshIdleStatementIsIdleButHealthyNotInterrupted() {
        assertEquals(
            VideoHealth.IdleButHealthy,
            videoHealthDecision(
                connected = true,
                videoWanted = true,
                lastFramePresentedAtMs = 0L,
                lastCaptureIdleHealthyAtMs = now - VIDEO_IDLE_FRESHNESS_MS,
                videoPathStartedAtMs = now - 60_000L,
                nowMs = now,
            ),
            "the host says 'unchanged desktop, deliberately skipping' — no false alarm",
        )
    }

    @Test
    fun frozenPictureWithLiveMetricsIsInterrupted() {
        // Metrics do not appear in the policy signature on purpose: there is
        // no way for them to prove the picture healthy. A stale frame with
        // no idle statement is an interruption regardless of metric ticks.
        assertEquals(
            VideoHealth.Interrupted,
            videoHealthDecision(
                connected = true,
                videoWanted = true,
                lastFramePresentedAtMs = now - VIDEO_PRESENTATION_THRESHOLD_MS - 1,
                lastCaptureIdleHealthyAtMs = 0L,
                videoPathStartedAtMs = now - 60_000L,
                nowMs = now,
            ),
        )
    }

    @Test
    fun freshFramesAreLive() {
        assertEquals(
            VideoHealth.Live,
            videoHealthDecision(
                connected = true,
                videoWanted = true,
                lastFramePresentedAtMs = now,
                lastCaptureIdleHealthyAtMs = 0L,
                videoPathStartedAtMs = now - 60_000L,
                nowMs = now,
            ),
        )
        // A frame outranks a stale idle statement even mid-idle.
        assertEquals(
            VideoHealth.Live,
            videoHealthDecision(
                connected = true,
                videoWanted = true,
                lastFramePresentedAtMs = now - VIDEO_PRESENTATION_THRESHOLD_MS,
                lastCaptureIdleHealthyAtMs = 0L,
                videoPathStartedAtMs = now - 60_000L,
                nowMs = now,
            ),
            "exactly at the presentation threshold is still Live",
        )
    }

    @Test
    fun connectedNoSignalIsStartingWithinGraceThenInterrupted() {
        val started = now - 1_000L
        assertEquals(
            VideoHealth.Starting,
            videoHealthDecision(
                connected = true,
                videoWanted = true,
                lastFramePresentedAtMs = 0L,
                lastCaptureIdleHealthyAtMs = 0L,
                videoPathStartedAtMs = started,
                nowMs = started + VIDEO_STARTING_GRACE_MS,
            ),
            "exactly at the grace edge is still Starting (Sunshine watchdog budget)",
        )
        assertEquals(
            VideoHealth.Interrupted,
            videoHealthDecision(
                connected = true,
                videoWanted = true,
                lastFramePresentedAtMs = 0L,
                lastCaptureIdleHealthyAtMs = 0L,
                videoPathStartedAtMs = started,
                nowMs = started + VIDEO_STARTING_GRACE_MS + 1,
            ),
            "past the grace a wanted path that produced nothing is interrupted",
        )
    }

    @Test
    fun disconnectOrUnwantedVideoIsUnavailable() {
        assertEquals(
            VideoHealth.Unavailable,
            videoHealthDecision(
                connected = false,
                videoWanted = true,
                lastFramePresentedAtMs = now,
                lastCaptureIdleHealthyAtMs = now,
                videoPathStartedAtMs = now,
                nowMs = now,
            ),
            "honest disconnect/error states own this; health must not double-book",
        )
        assertEquals(
            VideoHealth.Unavailable,
            videoHealthDecision(
                connected = true,
                videoWanted = false,
                lastFramePresentedAtMs = now,
                lastCaptureIdleHealthyAtMs = now,
                videoPathStartedAtMs = now,
                nowMs = now,
            ),
            "video-off path states own this",
        )
    }

    @Test
    fun aNewFrameRecoversAnInterruption() {
        assertEquals(
            VideoHealth.Live,
            videoHealthDecision(
                connected = true,
                videoWanted = true,
                lastFramePresentedAtMs = now - 2_000,
                lastCaptureIdleHealthyAtMs = 0L,
                videoPathStartedAtMs = now - 60_000L,
                nowMs = now,
            ),
            "an interruption recovers through rule 2, never a stale idle statement",
        )
    }

    @Test
    fun aGoneQuietIdleStatementDegradesToInterruptedNotIdleForever() {
        assertEquals(
            VideoHealth.Interrupted,
            videoHealthDecision(
                connected = true,
                videoWanted = true,
                lastFramePresentedAtMs = 0L,
                lastCaptureIdleHealthyAtMs = now - VIDEO_IDLE_FRESHNESS_MS - 1,
                videoPathStartedAtMs = now - 60_000L,
                nowMs = now,
            ),
            "the host stopped relaying the statement: the path must fall back honestly",
        )
    }

    @Test
    fun idleFromTheVeryStartIsStillIdleButHealthy() {
        assertEquals(
            VideoHealth.IdleButHealthy,
            videoHealthDecision(
                connected = true,
                videoWanted = true,
                lastFramePresentedAtMs = 0L,
                lastCaptureIdleHealthyAtMs = now - 1_000L,
                videoPathStartedAtMs = now - 2_000L,
                nowMs = now,
            ),
            "a desktop static since connect is normal, not a stall",
        )
    }

    @Test
    fun sunshineHealthIsDecidedOnlyByItsOwnSignals() {
        // Phase STREAMING with fresh decodes: Live.
        assertEquals(
            VideoHealth.Live,
            sunshineVideoHealth(
                sunshineVideoWanted = true,
                lastFramePresentedAtMs = now,
                sunshinePathStartedAtMs = now - 60_000L,
                nowMs = now,
            ),
        )
        // Decodes stopped past the presentation threshold: Interrupted —
        // and there is no idle-healthy rescue for Sunshine by construction.
        assertEquals(
            VideoHealth.Interrupted,
            sunshineVideoHealth(
                sunshineVideoWanted = true,
                lastFramePresentedAtMs = now - VIDEO_PRESENTATION_THRESHOLD_MS - 1,
                sunshinePathStartedAtMs = now - 60_000L,
                nowMs = now,
            ),
        )
        // A fresh phase re-arms the grace: a new attempt is Starting.
        assertEquals(
            VideoHealth.Starting,
            sunshineVideoHealth(
                sunshineVideoWanted = true,
                lastFramePresentedAtMs = 0L,
                sunshinePathStartedAtMs = now - 1_000L,
                nowMs = now,
            ),
        )
        // Not wanted (IDLE/FAILED phases): Unavailable — the existing honest
        // states own the presentation.
        assertEquals(
            VideoHealth.Unavailable,
            sunshineVideoHealth(
                sunshineVideoWanted = false,
                lastFramePresentedAtMs = now,
                sunshinePathStartedAtMs = now,
                nowMs = now,
            ),
        )
    }

    @Test
    fun companionActivityAloneNeverFlipsAnInterruptedSunshineStream() {
        // THE Sunshine isolation row: the stream went quiet (Interrupted by
        // its own decode clock) while the session's companion connection
        // stays fully alive — connected, metrics ticking, input flowing.
        // mergedVideoHealth receives only the paths' health; the companion
        // connection contributes no path (native video not wanted in
        // companion mode) and no signal, so the Sunshine verdict stands.
        val sunshine =
            sunshineVideoHealth(
                sunshineVideoWanted = true,
                lastFramePresentedAtMs = now - VIDEO_PRESENTATION_THRESHOLD_MS - 1,
                sunshinePathStartedAtMs = now - 60_000L,
                nowMs = now,
            )
        assertEquals(VideoHealth.Interrupted, sunshine)
        assertEquals(
            VideoHealth.Interrupted,
            mergedVideoHealth(listOf(sunshine)),
            "companion-only activity must not rescue an interrupted Sunshine stream",
        )
        // Even a healthy native path in parallel cannot mask it…
        assertEquals(
            VideoHealth.Interrupted,
            mergedVideoHealth(listOf(VideoHealth.Live, sunshine)),
        )
        // …and with no active path at all the channel carries Unavailable.
        assertEquals(VideoHealth.Unavailable, mergedVideoHealth(emptyList()))
    }
}
