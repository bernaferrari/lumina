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
import com.lumina.ui.res.sui_perf_place_bottom
import com.lumina.ui.res.sui_perf_place_bottom_left
import com.lumina.ui.res.sui_perf_place_bottom_right
import com.lumina.ui.res.sui_perf_place_left
import com.lumina.ui.res.sui_perf_place_right
import com.lumina.ui.res.sui_perf_place_top
import com.lumina.ui.res.sui_perf_place_top_left
import com.lumina.ui.res.sui_perf_place_top_right
import com.lumina.ui.text.fill
import org.jetbrains.compose.resources.StringResource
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
    /** A host-confirmed unchanged desktop, not a low-performance verdict. */
    val desktopIdle: Boolean = false,
) {
    /** Observations identify measured pressure, not a verdict about the whole connection. */
    fun observations(): List<StringResource> = buildList {
        if (roundTripMs != null && roundTripMs >= 80) add(Res.string.sui_perf_network_round_trip_high)
        if (packetLoss != null && packetLoss > 0) add(Res.string.sui_perf_network_packet_loss)
        if (encodeMs != null && frameBudgetMs != null && encodeMs > frameBudgetMs) add(Res.string.sui_perf_computer_encoding_over_budget)
        if (queuedFrames != null && queueCapacity != null && queuedFrames > 0 && queuedFrames >= queueCapacity) {
            add(Res.string.sui_perf_device_video_queue_full)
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
        desktopIdle = metrics?.desktopIdleHealthy == true,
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

internal enum class PerformanceOverlayPlacement(val label: StringResource) {
    TopLeft(Res.string.sui_perf_place_top_left),
    Top(Res.string.sui_perf_place_top),
    TopRight(Res.string.sui_perf_place_top_right),
    Left(Res.string.sui_perf_place_left),
    Right(Res.string.sui_perf_place_right),
    BottomLeft(Res.string.sui_perf_place_bottom_left),
    Bottom(Res.string.sui_perf_place_bottom),
    BottomRight(Res.string.sui_perf_place_bottom_right),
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

/**
 * [format] is an already resolved unit resource such as `%1$s ms`; null shows the bare number.
 * The unit is part of the translated format so it can sit before or after the number.
 */
internal fun performanceMetricValue(value: Double?, format: String?): String {
    val number = when {
        value == null -> return "—"
        value < 10 -> "${(value * 10).roundToInt() / 10.0}"
        else -> "${value.roundToInt()}"
    }
    return format?.fill(number) ?: number
}
