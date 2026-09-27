package com.lumina.ui.viewmodel.session

/**
 * Client-side video-health policy: how the session UI decides what state a
 * WANTED video path is in, as a small pure state machine over three
 * SEPARATE observations the reviewer demanded:
 *
 *  1. Connection health — is the session's own connection up? Disconnects
 *     and errors already have honest UI states; they own "Unavailable".
 *  2. Media-production health — did the SENDER produce media: a presented
 *     frame, or the host's explicit idle-but-healthy statement ("I captured
 *     the desktop, it is unchanged, I am deliberately skipping the encode")?
 *     Generic metrics (RTT, fps counters, bitrate) are NOT inputs: they
 *     observe the transport, never the picture, and must not be able to
 *     prove a frozen picture healthy.
 *  3. Presentation progress — [lastFramePresentedAtMs], the freshest frame
 *     the viewer actually presented.
 *
 * States:
 * - [VideoHealth.Starting]: connected + video wanted, no frame and no
 *   idle-healthy statement yet, within [VIDEO_STARTING_GRACE_MS] of the
 *   path's start. Matches the Sunshine stream watchdog budget: past the
 *   grace the path is [VideoHealth.Interrupted], not eternally "starting".
 * - [VideoHealth.Live]: a frame was presented within
 *   [VIDEO_PRESENTATION_THRESHOLD_MS].
 * - [VideoHealth.IdleButHealthy]: no recent frame, but — having presented
 *   at least one frame earlier in the path — a host-originated idle-healthy
 *   signal within [VIDEO_IDLE_FRESHNESS_MS]: the host probed capture and
 *   reports "unchanged desktop, deliberately skipping". A static desktop is
 *   NORMAL, not an alarm: the UI shows nothing.
 * - [VideoHealth.Interrupted]: connected + video wanted, but neither a
 *   frame nor an idle-healthy statement within their thresholds. This is
 *   the old "stall", now unambiguous: a frozen picture with live metrics
 *   lands here, because metrics are not an input.
 * - [VideoHealth.Unavailable]: connection down/error, or the video path is
 *   not wanted (video off, stream not live). The existing honest states own
 *   the presentation; the health channel just maps to it.
 *
 * All clocks are monotonic-ms from the watcher's single origin. 0 means
 * "never happened"; [videoPathStartedAtMs] arms the grace window wherever a
 * path (re)starts.
 */
enum class VideoHealth {
    Starting,
    Live,
    IdleButHealthy,
    Interrupted,
    Unavailable,
}

/** Presentation progress: a frame older than this no longer proves Live. */
internal const val VIDEO_PRESENTATION_THRESHOLD_MS: Long = 8_000

/**
 * Media-production freshness for the idle-healthy statement. The host relays
 * the statement every 2 s while its capture loop is deliberately skipping,
 * so 10 s tolerates five missed relays before the path degrades honestly.
 */
internal const val VIDEO_IDLE_FRESHNESS_MS: Long = 10_000

/**
 * Bounded grace for a wanted path that has produced nothing yet — the
 * Sunshine engine FAILs its own stream after 15 s without frames, so the
 * client matches that budget instead of waiting forever.
 */
internal const val VIDEO_STARTING_GRACE_MS: Long = 15_000

/** Watch cadence: well under every threshold, far above frame cadence. */
internal const val VIDEO_HEALTH_WATCH_TICK_MS: Long = 2_000

/**
 * Pure health truth table for one video path (native or Sunshine — see
 * [sunshineVideoHealth] for the Sunshine-specific mapping). Rules, in order:
 *
 * 1. `!connected || !videoWanted` → [VideoHealth.Unavailable] — the
 *    connection/video-off states are honest already; health must not
 *    double-book them.
 * 2. A frame presented within [presentationThresholdMs] →
 *    [VideoHealth.Live].
 * 3. Otherwise, an idle-healthy statement within [idleFreshnessMs] →
 *    [VideoHealth.IdleButHealthy] — but ONLY when a frame was presented at
 *    least once in this path ([lastFramePresentedAtMs] > 0): the host's
 *    desktop being unchanged does not prove this viewer received a usable
 *    image, so idle statements can never mask a missing first frame. This
 *    is the ONLY way a frameless path stays healthy, and it requires the
 *    host's explicit production statement — metrics can never earn it.
 * 4. Otherwise, if NO frame has EVER been presented (idle statements do
 *    not count) and the path is within [startingGraceMs] of
 *    [videoPathStartedAtMs] → [VideoHealth.Starting].
 * 5. Everything else → [VideoHealth.Interrupted]: frames stopped (or never
 *    came past the grace) with no idle statement. Recovery is rule 2 — the
 *    next presented frame.
 */
internal fun videoHealthDecision(
    connected: Boolean,
    videoWanted: Boolean,
    lastFramePresentedAtMs: Long,
    lastCaptureIdleHealthyAtMs: Long,
    videoPathStartedAtMs: Long,
    nowMs: Long,
    presentationThresholdMs: Long = VIDEO_PRESENTATION_THRESHOLD_MS,
    idleFreshnessMs: Long = VIDEO_IDLE_FRESHNESS_MS,
    startingGraceMs: Long = VIDEO_STARTING_GRACE_MS,
): VideoHealth {
    if (!connected || !videoWanted) return VideoHealth.Unavailable
    if (lastFramePresentedAtMs > 0 && nowMs - lastFramePresentedAtMs <= presentationThresholdMs) {
        return VideoHealth.Live
    }
    if (lastFramePresentedAtMs > 0 &&
        lastCaptureIdleHealthyAtMs > 0 &&
        nowMs - lastCaptureIdleHealthyAtMs <= idleFreshnessMs
    ) {
        return VideoHealth.IdleButHealthy
    }
    if (lastFramePresentedAtMs <= 0 && nowMs - videoPathStartedAtMs <= startingGraceMs) {
        return VideoHealth.Starting
    }
    return VideoHealth.Interrupted
}

/**
 * Sunshine paths measure ONLY their own decode/watchdog signals: decoded
 * frame bumps feed [lastFramePresentedAtMs], phase transitions re-arm
 * [sunshinePathStartedAtMs], and phase FAILED already carries an honest
 * error state of its own — it maps to [VideoHealth.Unavailable] here so the
 * existing copy owns the presentation. There is deliberately NO
 * idle-healthy input: the Sunshine host never sends one, and no
 * companion-connection signal (connection state, metrics, input activity)
 * may feed this decision — the session connection is not passed in at all.
 */
internal fun sunshineVideoHealth(
    sunshineVideoWanted: Boolean,
    lastFramePresentedAtMs: Long,
    sunshinePathStartedAtMs: Long,
    nowMs: Long,
    presentationThresholdMs: Long = VIDEO_PRESENTATION_THRESHOLD_MS,
    startingGraceMs: Long = VIDEO_STARTING_GRACE_MS,
): VideoHealth {
    if (!sunshineVideoWanted) return VideoHealth.Unavailable
    return videoHealthDecision(
        connected = true,
        videoWanted = true,
        lastFramePresentedAtMs = lastFramePresentedAtMs,
        lastCaptureIdleHealthyAtMs = 0L,
        videoPathStartedAtMs = sunshinePathStartedAtMs,
        nowMs = nowMs,
        presentationThresholdMs = presentationThresholdMs,
        idleFreshnessMs = 0L,
        startingGraceMs = startingGraceMs,
    )
}

/**
 * Merge the active paths' health into the one exposed side-channel.
 * Precedence: any [VideoHealth.Interrupted] wins (it is the only state with
 * an actionable card), then [VideoHealth.Starting], then
 * [VideoHealth.IdleButHealthy], then [VideoHealth.Live]. With no active
 * path the session simply has no wanted video: [VideoHealth.Unavailable].
 */
internal fun mergedVideoHealth(paths: List<VideoHealth>): VideoHealth = when {
    VideoHealth.Interrupted in paths -> VideoHealth.Interrupted
    VideoHealth.Starting in paths -> VideoHealth.Starting
    VideoHealth.IdleButHealthy in paths -> VideoHealth.IdleButHealthy
    VideoHealth.Live in paths -> VideoHealth.Live
    else -> VideoHealth.Unavailable
}
