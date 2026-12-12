package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.StreamMetrics
import com.lumina.engine.protocol.DesktopCompanionStreamPerformance
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.Res
import com.lumina.ui.res.perf_desktop_idle
import com.lumina.ui.res.perf_frame_rate
import com.lumina.ui.res.perf_move_panel
import com.lumina.ui.res.perf_network_latency
import com.lumina.ui.res.perf_received_frame_rate
import com.lumina.ui.res.perf_recent_activity
import com.lumina.ui.res.perf_stream_resolution
import com.lumina.ui.res.session_about_these_readings
import com.lumina.ui.res.session_close_performance_graphs
import com.lumina.ui.res.session_disconnected_readings_paused
import com.lumina.ui.res.session_drag_performance_graphs
import com.lumina.ui.res.session_encode_queue
import com.lumina.ui.res.session_fps
import com.lumina.ui.res.session_fps_and_encoding_time_are_averages
import com.lumina.ui.res.session_frame_age
import com.lumina.ui.res.session_ms
import com.lumina.ui.res.session_no_recent_measurements
import com.lumina.ui.res.session_over_the_last_30_seconds
import com.lumina.ui.res.session_performance
import com.lumina.ui.res.session_position_performance_graphs
import com.lumina.ui.res.session_readings_paused
import com.lumina.ui.res.settings_collapsed
import com.lumina.ui.res.settings_expanded
import com.lumina.ui.text.fill
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import org.jetbrains.compose.resources.stringResource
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
    resolution: IntSize? = null,
    desktopIdle: Boolean = false,
    /** Non-null when Sunshine owns the displayed picture; native dimensions may be stale. */
    sunshineStream: SunshineStreamState? = null,
) {
    val readings = remember(metrics) { PerformanceReadings() }
    // Watching a remote desktop does not require keyboard focus. Keep sampling
    // while the mounted session is connected, including behind another app.
    val active = connected
    val confirmedIdle by rememberUpdatedState(desktopIdle && connected)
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
                    if (confirmedIdle) StreamMetrics(desktopIdleHealthy = true) else readings.metrics.takeIf { fresh },
                    readings.host.takeIf { hostFresh },
                )
                samples = appendPerformanceSample(samples, sample)
                delay(500)
            }
        }
    }
    val receivedResolution = if (sunshineStream != null) {
        sunshineStream.takeIf { it.phase == SunshineStreamPhase.STREAMING && it.width > 0 && it.height > 0 }
            ?.let { IntSize(it.width, it.height) }
    } else {
        resolution
    }
    SessionPerformanceGraphs(samples, active, connected, onClose, modifier, receivedResolution, desktopIdle)
}

/** Local pointer targets occupy only the card; the rest of the picture remains interactive. */
@Composable
internal fun SessionPerformanceGraphs(
    samples: List<SessionPerformanceSample>,
    active: Boolean,
    connected: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    resolution: IntSize? = null,
    desktopIdle: Boolean = false,
) {
    val l10nDragPerformanceGraphs = stringResource(Res.string.session_drag_performance_graphs)
    val l10nPerformance = stringResource(Res.string.session_performance)
    val l10nAboutTheseReadings = stringResource(Res.string.session_about_these_readings)
    val l10nPositionPerformanceGraphs = stringResource(Res.string.session_position_performance_graphs)
    val l10nClosePerformanceGraphs = stringResource(Res.string.session_close_performance_graphs)
    val l10nDisplayFpsAvg = stringResource(Res.string.perf_frame_rate)
    val l10nReceivedFpsAvg = stringResource(Res.string.perf_received_frame_rate)
    val l10nNetworkRoundTrip = stringResource(Res.string.perf_network_latency)
    val l10nValueMs = stringResource(Res.string.session_ms)
    val l10nFrameAge = stringResource(Res.string.session_frame_age)
    val l10nEncodeQueue = stringResource(Res.string.session_encode_queue)
    val l10nDisconnectedReadingsPaused = stringResource(Res.string.session_disconnected_readings_paused)
    val l10nReadingsPaused = stringResource(Res.string.session_readings_paused)
    val l10nNoRecentMeasurements = stringResource(Res.string.session_no_recent_measurements)
    val l10nRecentActivity = stringResource(Res.string.perf_recent_activity)
    val l10nDesktopIdle = stringResource(Res.string.perf_desktop_idle)
    val l10nFpsValue = stringResource(Res.string.session_fps)
    val l10nFpsAndEncodingTime = stringResource(Res.string.session_fps_and_encoding_time_are_averages)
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
        val confirmedIdle = active && connected && desktopIdle
        Surface(
            Modifier.offset { position }
                .width(minOf(304.dp, (maxWidth - 16.dp).coerceAtLeast(0.dp)))
                .heightIn(max = (maxHeight - 16.dp).coerceAtLeast(0.dp))
                .onSizeChanged { panelSize = it }
                .testTag("session-performance-graphs"),
            shape = LuminaCorners.Pane,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 3.dp,
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Row(
                        Modifier.weight(1f).heightIn(min = 44.dp)
                            .semantics { contentDescription = l10nDragPerformanceGraphs }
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
                        Icon(
                            OmarchyHomeIcons.Drag,
                            null,
                            Modifier.size(LuminaIconSize.Small),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(l10nPerformance, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { about = !about }) {
                        Icon(OmarchyHomeIcons.Info, l10nAboutTheseReadings, Modifier.size(LuminaIconSize.Medium))
                    }
                    Box {
                        OmarchyTextButton(
                            onClick = { positionsOpen = true },
                            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = l10nPositionPerformanceGraphs },
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            Text(stringResource(Res.string.perf_move_panel), style = MaterialTheme.typography.labelMedium)
                        }
                        OmarchyDropdownMenu(positionsOpen, onDismissRequest = { positionsOpen = false }) {
                            PerformanceOverlayPlacement.entries.forEach { target ->
                                OmarchyDropdownMenuItem(
                                    text = { Text(stringResource(target.label)) },
                                    trailingIcon = {
                                        if (placement ==
                                            target
                                        ) {
                                            Icon(OmarchyHomeIcons.Check, null, Modifier.size(LuminaIconSize.Medium))
                                        }
                                    },
                                    onClick = {
                                        dragging = null
                                        placement = target
                                        positionsOpen = false
                                    },
                                )
                            }
                        }
                    }
                    IconButton(onClick = onClose) {
                        Icon(OmarchyHomeIcons.Close, l10nClosePerformanceGraphs, Modifier.size(LuminaIconSize.Medium))
                    }
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 32.dp).testTag("session-performance-resolution"),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(Res.string.perf_stream_resolution),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // Frame geometry is valid while idle; measurement freshness
                    // and configured quality targets do not describe its pixels.
                    val size = resolution?.takeIf { connected && it.width > 0 && it.height > 0 }
                    Text(
                        size?.let { "${it.width} × ${it.height}" } ?: "—",
                        style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                        maxLines = 1,
                    )
                }
                PerformanceGraph(
                    if (latest?.presented ==
                        true
                    ) {
                        l10nDisplayFpsAvg
                    } else {
                        l10nReceivedFpsAvg
                    },
                    samples,
                    { it.fps },
                    latest?.fps,
                    60.0,
                    l10nFpsValue,
                    displayValue = l10nDesktopIdle.takeIf { confirmedIdle || latest?.desktopIdle == true },
                )
                PerformanceGraph(l10nNetworkRoundTrip, samples, { it.roundTripMs }, latest?.roundTripMs, 100.0, l10nValueMs)
                PerformanceGraph(l10nFrameAge, samples, { it.frameAgeMs }, latest?.frameAgeMs, 100.0, l10nValueMs)
                // The compact view shows readings, not speculative diagnoses.
                // Keep one fixed-height status line so measurements never resize it.
                val measuredReadings = latest?.let {
                    it.fps != null || it.roundTripMs != null || it.encodeMs != null || it.desktopIdle
                } == true
                val hasRecentReadings = confirmedIdle || measuredReadings
                val status = when {
                    !connected -> l10nDisconnectedReadingsPaused
                    !active -> l10nReadingsPaused
                    !hasRecentReadings -> l10nNoRecentMeasurements
                    else -> l10nRecentActivity
                }
                Text(
                    status,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    minLines = 1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
                if (about) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    val encode = performanceMetricValue(latest?.encodeMs, l10nValueMs)
                    val queue = latest?.queuedFrames?.let { "$it/${latest.queueCapacity}" } ?: "—"
                    Text(
                        l10nEncodeQueue.fill(encode, queue),
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    latest?.observations()?.firstOrNull()?.let { observation ->
                        Text(
                            stringResource(observation),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        l10nFpsAndEncodingTime,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
            }
        }
    }
}

/** Inline readings for the session-details dialog: same samples and units, no drag chrome or nested scroll. */
@Composable
internal fun PerformanceReadingsContent(
    samples: List<SessionPerformanceSample>,
    active: Boolean,
    connected: Boolean,
    resolution: IntSize?,
    desktopIdle: Boolean = false,
) {
    val latest = samples.lastOrNull().takeIf { active }
    val confirmedIdle = active && connected && desktopIdle
    var about by remember { mutableStateOf(false) }
    val l10nDisplayFpsAvg = stringResource(Res.string.perf_frame_rate)
    val l10nReceivedFpsAvg = stringResource(Res.string.perf_received_frame_rate)
    val l10nNetworkRoundTrip = stringResource(Res.string.perf_network_latency)
    val l10nValueMs = stringResource(Res.string.session_ms)
    val l10nFrameAge = stringResource(Res.string.session_frame_age)
    val l10nDisconnectedReadingsPaused = stringResource(Res.string.session_disconnected_readings_paused)
    val l10nReadingsPaused = stringResource(Res.string.session_readings_paused)
    val l10nNoRecentMeasurements = stringResource(Res.string.session_no_recent_measurements)
    val l10nRecentActivity = stringResource(Res.string.perf_recent_activity)
    val l10nDesktopIdle = stringResource(Res.string.perf_desktop_idle)
    val l10nFpsValue = stringResource(Res.string.session_fps)
    val l10nFpsAndEncodingTime = stringResource(Res.string.session_fps_and_encoding_time_are_averages)
    val l10nEncodeQueue = stringResource(Res.string.session_encode_queue)
    val l10nAboutTheseReadings = stringResource(Res.string.session_about_these_readings)
    val l10nAboutState = stringResource(if (about) Res.string.settings_expanded else Res.string.settings_collapsed)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 36.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(
                stringResource(Res.string.perf_stream_resolution),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val size = resolution?.takeIf { connected && it.width > 0 && it.height > 0 }
            Text(
                size?.let { "${it.width} × ${it.height}" } ?: "—",
                style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
        }
        PerformanceGraph(
            if (latest?.presented == true) l10nDisplayFpsAvg else l10nReceivedFpsAvg,
            samples,
            { it.fps },
            latest?.fps,
            60.0,
            l10nFpsValue,
            displayValue = l10nDesktopIdle.takeIf { confirmedIdle || latest?.desktopIdle == true },
        )
        PerformanceGraph(l10nNetworkRoundTrip, samples, { it.roundTripMs }, latest?.roundTripMs, 100.0, l10nValueMs)
        PerformanceGraph(l10nFrameAge, samples, { it.frameAgeMs }, latest?.frameAgeMs, 100.0, l10nValueMs)
        val measuredReadings = latest?.let { it.fps != null || it.roundTripMs != null || it.encodeMs != null || it.desktopIdle } == true
        val hasRecentReadings = confirmedIdle || measuredReadings
        val status = when {
            !connected -> l10nDisconnectedReadingsPaused
            !active -> l10nReadingsPaused
            !hasRecentReadings -> l10nNoRecentMeasurements
            else -> l10nRecentActivity
        }
        Text(
            status,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        OmarchyTextButton(
            onClick = { about = !about },
            modifier = Modifier.heightIn(min = 48.dp).semantics {
                contentDescription = l10nAboutTheseReadings
                stateDescription =
                    l10nAboutState
            },
        ) {
            Text(stringResource(Res.string.session_about_these_readings))
        }
        if (about) {
            val encode = performanceMetricValue(latest?.encodeMs, l10nValueMs)
            val queue = latest?.queuedFrames?.let { "$it/${latest.queueCapacity}" } ?: "—"
            Text(
                l10nEncodeQueue.fill(encode, queue),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            latest?.observations()?.firstOrNull()?.let {
                Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(l10nFpsAndEncodingTime, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Samples the live stream for inline performance content. */
@Composable
internal fun InlineSessionPerformanceContent(
    metrics: StateFlow<StreamMetrics>,
    hostPerformance: DesktopCompanionStreamPerformance?,
    connected: Boolean,
    resolution: IntSize?,
    desktopIdle: Boolean,
    sunshineStream: SunshineStreamState?,
) {
    val readings = remember(metrics) { PerformanceReadings() }
    val active = connected
    val confirmedIdle by rememberUpdatedState(desktopIdle && connected)
    var samples by remember(metrics) { mutableStateOf(emptyList<SessionPerformanceSample>()) }
    val clock = remember(metrics) { TimeSource.Monotonic.markNow() }
    LaunchedEffect(hostPerformance, active) {
        readings.host = hostPerformance.takeIf { active }
        readings.hostReceived = TimeSource.Monotonic.markNow().takeIf { active }
    }
    LaunchedEffect(metrics, active) {
        readings.metrics = null
        readings.received = null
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
                samples = appendPerformanceSample(
                    samples,
                    sessionPerformanceSample(
                        clock.elapsedNow().inWholeMilliseconds,
                        if (confirmedIdle) StreamMetrics(desktopIdleHealthy = true) else readings.metrics.takeIf { fresh },
                        readings.host.takeIf { hostFresh },
                    ),
                )
                delay(500)
            }
        }
    }
    val receivedResolution = if (sunshineStream != null) {
        sunshineStream.takeIf {
            it.phase == SunshineStreamPhase.STREAMING && it.width > 0 && it.height > 0
        }?.let { IntSize(it.width, it.height) }
    } else {
        resolution
    }
    PerformanceReadingsContent(samples, active, connected, receivedResolution, desktopIdle)
}

@Composable
private fun PerformanceGraph(
    label: String,
    samples: List<SessionPerformanceSample>,
    value: (SessionPerformanceSample) -> Double?,
    current: Double?,
    floor: Double,
    format: String?,
    displayValue: String? = null,
) {
    val l10nOverTheLast30 = stringResource(Res.string.session_over_the_last_30_seconds)
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(
                label,
                Modifier.weight(1f).padding(end = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                displayValue ?: performanceMetricValue(current, format),
                style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                modifier = Modifier.widthIn(min = 44.dp),
            )
        }
        Canvas(Modifier.fillMaxWidth().height(20.dp).semantics { contentDescription = l10nOverTheLast30.fill(label) }) {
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
