package com.lumina.ui.components.session

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.lumina.domain.model.StreamMetrics
import com.lumina.engine.protocol.DesktopCompanionStreamPerformance
import kotlin.math.roundToInt

internal data class SessionPerformanceSample(
    val timeMs: Long,
    val fps: Double? = null,
    val presented: Boolean = false,
    val roundTripMs: Double? = null,
    val frameAgeMs: Double? = null,
    val encodeMs: Double? = null,
    val frameBudgetMs: Double? = null,
    val queuedFrames: Int? = null,
    val queueCapacity: Int? = null,
    val packetLoss: Double? = null,
) {
    /** Observations identify measured pressure, not a verdict about the whole connection. */
    fun observations(): List<String> = buildList {
        if (roundTripMs != null && roundTripMs >= 80) add("Network: reported round-trip time is high.")
        if (packetLoss != null && packetLoss > 0) add("Network: packet loss was reported.")
        if (encodeMs != null && frameBudgetMs != null && encodeMs > frameBudgetMs) add("Computer: encoding exceeds its frame budget.")
        if (queuedFrames != null && queueCapacity != null && queuedFrames > 0 && queuedFrames >= queueCapacity) {
            add("This device: the video queue is full.")
        }
    }
}

/** Zero-valued defaults and idle heartbeats are not measurements of a perfect connection. */
internal fun sessionPerformanceSample(
    timeMs: Long,
    metrics: StreamMetrics?,
    host: DesktopCompanionStreamPerformance?,
): SessionPerformanceSample {
    val measured = metrics?.takeUnless { it.desktopIdleHealthy }
    val hostMeasured = host?.takeIf { it.error == null && it.encodedFrames > 0 && it.encodeTimeUs >= 0 && it.elapsedUs > 0 }
    fun Double.positive() = takeIf { it.isFinite() && it > 0 }
    return SessionPerformanceSample(
        timeMs = timeMs,
        fps = measured?.presentedFps?.positive() ?: measured?.deliveredFps?.positive() ?: measured?.fps?.positive(),
        presented = measured?.presentedFps?.positive() != null,
        roundTripMs = measured?.latencyMs?.positive(),
        frameAgeMs = measured?.frameAgeMs?.positive(),
        encodeMs = hostMeasured?.let { it.encodeTimeUs.toDouble() / it.encodedFrames / 1_000.0 },
        frameBudgetMs = hostMeasured?.fps?.takeIf { it > 0 }?.let { 1_000.0 / it },
        queuedFrames = measured?.takeIf { it.queueCapacity > 0 }?.let { it.queueDepth.coerceIn(0, it.queueCapacity) },
        queueCapacity = measured?.queueCapacity?.takeIf { it > 0 },
        packetLoss = measured?.packetLoss?.takeIf { it.isFinite() && it > 0 && it <= 1 },
    )
}

/** At two samples per second, bounded to the most recent thirty seconds. Missing values remain gaps. */
internal fun appendPerformanceSample(
    history: List<SessionPerformanceSample>,
    sample: SessionPerformanceSample,
): List<SessionPerformanceSample> =
    (history.filter { it.timeMs > sample.timeMs - 30_000 && it.timeMs < sample.timeMs } + sample).takeLast(60)

internal enum class PerformanceOverlayPlacement(val label: String) {
    TopLeft("Top left"),
    Top("Top"),
    TopRight("Top right"),
    Left("Left"),
    Right("Right"),
    BottomLeft("Bottom left"),
    Bottom("Bottom"),
    BottomRight("Bottom right"),
}

internal fun clampPerformancePosition(position: IntOffset, viewport: IntSize, panel: IntSize): IntOffset = IntOffset(
    position.x.coerceIn(0, (viewport.width - panel.width).coerceAtLeast(0)),
    position.y.coerceIn(0, (viewport.height - panel.height).coerceAtLeast(0)),
)

internal fun performanceOverlayPosition(placement: PerformanceOverlayPlacement, viewport: IntSize, panel: IntSize, inset: Int): IntOffset {
    val right = (viewport.width - panel.width - inset).coerceAtLeast(0)
    val bottom = (viewport.height - panel.height - inset).coerceAtLeast(0)
    val left = inset.coerceIn(0, right)
    val top = inset.coerceIn(0, bottom)
    val x = when (placement) {
        PerformanceOverlayPlacement.TopLeft, PerformanceOverlayPlacement.Left, PerformanceOverlayPlacement.BottomLeft -> left
        PerformanceOverlayPlacement.TopRight, PerformanceOverlayPlacement.Right, PerformanceOverlayPlacement.BottomRight -> right
        else -> (left + right) / 2
    }
    val y = when (placement) {
        PerformanceOverlayPlacement.TopLeft, PerformanceOverlayPlacement.Top, PerformanceOverlayPlacement.TopRight -> top
        PerformanceOverlayPlacement.BottomLeft, PerformanceOverlayPlacement.Bottom, PerformanceOverlayPlacement.BottomRight -> bottom
        else -> (top + bottom) / 2
    }
    return clampPerformancePosition(IntOffset(x, y), viewport, panel)
}

internal fun nearestPerformancePlacement(position: IntOffset, viewport: IntSize, panel: IntSize, inset: Int): PerformanceOverlayPlacement =
    PerformanceOverlayPlacement.entries.minBy { placement ->
        val target = performanceOverlayPosition(placement, viewport, panel, inset)
        val dx = (position.x - target.x).toDouble()
        val dy = (position.y - target.y).toDouble()
        dx * dx + dy * dy
    }

internal fun performanceMetricValue(value: Double?, suffix: String): String = when {
    value == null -> "—"
    value < 10 -> "${(value * 10).roundToInt() / 10.0}$suffix"
    else -> "${value.roundToInt()}$suffix"
}
