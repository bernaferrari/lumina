package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.StreamMetrics
import com.lumina.engine.protocol.DesktopCompanionStreamPerformance
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.home.OmarchyHomeIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlin.math.roundToInt
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** A collector stores readings without recomposing the video or graph at frame frequency. */
private class PerformanceReadings {
    var metrics: StreamMetrics? = null
    var received: TimeMark? = null
    var host: DesktopCompanionStreamPerformance? = null
    var hostReceived: TimeMark? = null
}

@Composable
internal fun SessionPerformanceOverlay(
    metrics: StateFlow<StreamMetrics>,
    hostPerformance: DesktopCompanionStreamPerformance?,
    connected: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val readings = remember(metrics) { PerformanceReadings() }
    val active = connected && LocalWindowInfo.current.isWindowFocused
    var samples by remember(metrics) { mutableStateOf(emptyList<SessionPerformanceSample>()) }
    val clock = remember(metrics) { TimeSource.Monotonic.markNow() }
    LaunchedEffect(hostPerformance, active) {
        readings.host = hostPerformance.takeIf { active }
        readings.hostReceived = TimeSource.Monotonic.markNow().takeIf { active }
    }
    LaunchedEffect(metrics, active) {
        readings.metrics = null
        readings.received = null
        // StateFlow replays its cache on show/resume. Wait for a new report before
        // calling that reading recent; a quiet desktop may have no new measurement.
        if (active) {
            metrics.drop(1).collect {
                readings.metrics = it
                readings.received = TimeSource.Monotonic.markNow()
            }
        }
    }
    LaunchedEffect(active, metrics) {
        if (active) {
            while (true) {
                val fresh = readings.received?.elapsedNow()?.inWholeMilliseconds?.let { it < 3_000 } == true
                val hostFresh = readings.hostReceived?.elapsedNow()?.inWholeMilliseconds?.let { it < 5_000 } == true
                val sample = sessionPerformanceSample(
                    clock.elapsedNow().inWholeMilliseconds,
                    readings.metrics.takeIf { fresh },
                    readings.host.takeIf { hostFresh },
                )
                samples = appendPerformanceSample(samples, sample)
                delay(500)
            }
        }
    }
    SessionPerformanceGraphs(samples, active, connected, onClose, modifier)
}

/** Local pointer targets occupy only the card; the rest of the picture remains interactive. */
@Composable
internal fun SessionPerformanceGraphs(
    samples: List<SessionPerformanceSample>,
    active: Boolean,
    connected: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var placement by remember { mutableStateOf(PerformanceOverlayPlacement.TopRight) }
    var panelSize by remember { mutableStateOf(IntSize.Zero) }
    var dragging by remember { mutableStateOf<IntOffset?>(null) }
    var positionsOpen by remember { mutableStateOf(false) }
    var about by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val viewport = with(density) { IntSize(maxWidth.roundToPx(), maxHeight.roundToPx()) }
        val inset = with(density) { 8.dp.roundToPx() }
        val anchored = performanceOverlayPosition(placement, viewport, panelSize, inset)
        val position = dragging?.let { clampPerformancePosition(it, viewport, panelSize) } ?: anchored
        val latest = samples.lastOrNull().takeIf { active }
        Surface(
            Modifier.offset { position }
                .width(minOf(280.dp, (maxWidth - 16.dp).coerceAtLeast(0.dp)))
                .heightIn(max = (maxHeight - 16.dp).coerceAtLeast(0.dp))
                .onSizeChanged { panelSize = it }
                .testTag("session-performance-graphs")
                // Children see their normal press/drag events first. Any remaining card gesture
                // is consumed locally, including clicks on labels and scroll-wheel movement.
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(PointerEventPass.Final).changes.forEach { it.consume() }
                    }
                },
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 3.dp,
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp)) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Row(
                        Modifier.weight(1f).heightIn(min = 44.dp)
                            .semantics { contentDescription = "Drag performance graphs" }
                            .testTag("session-performance-drag")
                            .pointerInput(viewport, panelSize, placement) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    down.consume()
                                    var moved = Offset.Zero
                                    dragging = anchored
                                    try {
                                        while (true) {
                                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                            moved += change.position - change.previousPosition
                                            dragging = clampPerformancePosition(
                                                IntOffset(anchored.x + moved.x.roundToInt(), anchored.y + moved.y.roundToInt()),
                                                viewport,
                                                panelSize,
                                            )
                                            change.consume()
                                            if (!change.pressed) {
                                                dragging?.let { placement = nearestPerformancePlacement(it, viewport, panelSize, inset) }
                                                break
                                            }
                                        }
                                    } finally {
                                        dragging = null
                                    }
                                }
                            },
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(OmarchyHomeIcons.Drag, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("Performance", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { about = !about }, Modifier.size(44.dp)) {
                        Icon(OmarchyHomeIcons.Info, "About these readings", Modifier.size(18.dp))
                    }
                    Box {
                        IconButton(onClick = { positionsOpen = true }, Modifier.size(44.dp)) {
                            Icon(OmarchyHomeIcons.PictureInPicture, "Position performance graphs", Modifier.size(18.dp))
                        }
                        OmarchyDropdownMenu(positionsOpen, onDismissRequest = { positionsOpen = false }) {
                            PerformanceOverlayPlacement.entries.forEach { target ->
                                OmarchyDropdownMenuItem(
                                    text = { Text(target.label) },
                                    trailingIcon = { if (placement == target) Icon(OmarchyHomeIcons.Check, null, Modifier.size(18.dp)) },
                                    onClick = {
                                        dragging = null
                                        placement = target
                                        positionsOpen = false
                                    },
                                )
                            }
                        }
                    }
                    IconButton(onClick = onClose, Modifier.size(44.dp)) {
                        Icon(OmarchyHomeIcons.Close, "Close performance graphs", Modifier.size(18.dp))
                    }
                }
                PerformanceGraph(
                    if (latest?.presented ==
                        true
                    ) {
                        "Display FPS · avg"
                    } else {
                        "Received FPS · avg"
                    },
                    samples,
                    { it.fps },
                    latest?.fps,
                    60.0,
                    "",
                )
                PerformanceGraph("Network round-trip", samples, { it.roundTripMs }, latest?.roundTripMs, 100.0, " ms")
                PerformanceGraph("Frame age", samples, { it.frameAgeMs }, latest?.frameAgeMs, 100.0, " ms")
                val encode = performanceMetricValue(latest?.encodeMs, " ms")
                val queue = latest?.queuedFrames?.let { "$it/${latest.queueCapacity}" } ?: "—"
                Text(
                    "Encode $encode · Queue $queue",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                val observation = when {
                    !connected -> "Disconnected · readings paused"
                    !active -> "Readings paused"
                    latest == null || (latest.fps == null && latest.roundTripMs == null && latest.encodeMs == null) ->
                        "No recent measurements"
                    latest.observations().isNotEmpty() -> latest.observations().first()
                    else -> "Last 30 seconds · no clear bottleneck"
                }
                Text(
                    observation,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp, bottom = 6.dp),
                )
                if (about) {
                    Text(
                        "FPS and encoding time are averages; an unchanged desktop sends fewer frames. Round-trip measures the network. Frame age is the latest video-stage reading and can include clock differences; it isn’t click-to-screen delay. — means no recent measurement. These readings cannot always identify the cause of a slowdown.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PerformanceGraph(
    label: String,
    samples: List<SessionPerformanceSample>,
    value: (SessionPerformanceSample) -> Double?,
    current: Double?,
    floor: Double,
    suffix: String,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                performanceMetricValue(current, suffix),
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                modifier = Modifier.widthIn(min = 44.dp),
            )
        }
        Canvas(Modifier.fillMaxWidth().height(22.dp).semantics { contentDescription = "$label over the last 30 seconds" }) {
            drawLine(colors.outlineVariant, Offset(0f, size.height), Offset(size.width, size.height), 1f)
            val end = samples.lastOrNull()?.timeMs ?: return@Canvas
            val maximum = maxOf(floor, samples.mapNotNull(value).maxOrNull() ?: floor)
            val path = Path()
            var continuation = false
            samples.forEach { sample ->
                val measured = value(sample)
                if (measured == null) {
                    continuation = false
                } else {
                    val x = ((sample.timeMs - (end - 30_000)).toFloat() / 30_000).coerceIn(0f, 1f) * size.width
                    val y = size.height * (1 - (measured / maximum).coerceIn(0.0, 1.0)).toFloat()
                    if (continuation) path.lineTo(x, y) else path.moveTo(x, y)
                    continuation = true
                }
            }
            drawPath(path, colors.primary, style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round))
            samples.lastOrNull()?.let(value)?.let { measured ->
                val y = size.height * (1 - (measured / maximum).coerceIn(0.0, 1.0)).toFloat()
                drawCircle(colors.primary, radius = 2.dp.toPx(), center = Offset(size.width - 2.dp.toPx(), y))
            }
        }
    }
}
