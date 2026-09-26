package com.lumina.ui.viewmodel.session

/**
 * Client-side video-stall policy: how the session UI decides that a wanted
 * video path has gone quiet while the connection itself is still up.
 *
 * Liveness signals (both measured on the current engine):
 * - Native (QUIC/MOQ/WebRTC bridge) sessions deliver decoded frames through
 *   the session engine's frame callback, and the viewer pumps additionally
 *   emit a metrics snapshot every 15 frames. The Lumina host skips encoding
 *   an entirely unchanged desktop (tile diff → static-skip), so on a fully
 *   static desktop both signals legitimately rest; treating
 *   max(lastFrameAt, lastMetricsAt) as THE liveness signal still covers the
 *   case where the decode/presentation pipeline keeps ticking (metrics move)
 *   while the frame-callback path is wedged.
 * - Sunshine sessions decode on-platform; the engine's own stream loop fails
 *   a stream after 15s without frames. The threshold below surfaces the
 *   interruption before that watchdog tears the stream down, while the
 *   session connection — and every control riding it — stays up.
 *
 * A stall is only ever a FRAMES reason: the watcher consults this only while
 * the connection is CONNECTED, because disconnects and errors already have
 * honest UI states of their own.
 */
internal const val VIDEO_STALL_THRESHOLD_MS: Long = 8_000

/** Watch cadence: well under the threshold, far above frame cadence. */
internal const val VIDEO_STALL_WATCH_TICK_MS: Long = 2_000

/**
 * Pure stall truth table. Stalled means: the connection is up, a video path
 * was wanted (wanted-and-live: streaming or connecting), and neither a frame
 * nor a metrics tick has arrived for longer than [thresholdMs].
 *
 * `lastFrameAtMs`/`lastMetricsAtMs` are monotonic-ms clocks (0 = the path has
 * never produced a signal — still connecting, never stalled; the watcher arms
 * both timestamps when a stream starts, so a real path always measures from
 * its own start).
 */
internal fun stallDecision(
    connected: Boolean,
    videoWanted: Boolean,
    lastFrameAtMs: Long,
    lastMetricsAtMs: Long,
    nowMs: Long,
    thresholdMs: Long = VIDEO_STALL_THRESHOLD_MS,
): Boolean {
    if (!connected || !videoWanted) return false
    if (lastFrameAtMs <= 0L && lastMetricsAtMs <= 0L) return false
    return nowMs - maxOf(lastFrameAtMs, lastMetricsAtMs) > thresholdMs
}
