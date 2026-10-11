package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.settings.ConnectedChoiceRow
import com.lumina.ui.res.*
import com.lumina.ui.viewmodel.session.StreamPerformancePhase
import com.lumina.ui.viewmodel.session.StreamPerformanceState
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToLong

@Composable
internal fun StreamPerformanceComparisonDialog(
    state: StreamPerformanceState,
    advertisedModes: List<String>,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onApply: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var selected by remember(state.results) { mutableStateOf(state.results.firstOrNull { it.error == null }?.mode?.id) }
    var detailsShown by remember { mutableStateOf(false) }
    val restoring = state.phase == StreamPerformancePhase.Restoring
    OmarchyAlertDialog(
        onDismissRequest = { if (state.busy) onCancel() else onDismiss() },
        title = { Text(stringResource(Res.string.ui_compare_streaming_modes_57d909)) },
        dismissButton = {
            OmarchyTextButton(
                onClick = { if (state.busy) onCancel() else onDismiss() },
                enabled = !restoring,
            ) { Text(if (state.busy) "Cancel test" else "Close") }
        },
        confirmButton = {
            when (state.phase) {
                StreamPerformancePhase.Ready -> OmarchyButton(
                    onClick = { selected?.let(onApply) },
                    enabled = selected != null,
                ) { Text(stringResource(Res.string.ui_use_selected_mode_61fe1f)) }
                StreamPerformancePhase.Idle, StreamPerformancePhase.Cancelled, StreamPerformancePhase.Failed ->
                    OmarchyButton(onClick = onStart, enabled = advertisedModes.isNotEmpty()) {
                        Text(stringResource(Res.string.ui_start_comparison_44772e))
                    }
                StreamPerformancePhase.Applied ->
                    OmarchyButton(onClick = onStart, enabled = advertisedModes.isNotEmpty()) {
                        Text(stringResource(Res.string.ui_run_again_3e310b))
                    }
                else -> Unit
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if ("gpu" in advertisedModes) {
                        "Test CPU and GPU to compare speed and video data."
                    } else {
                        "Test CPU to measure speed and video data."
                    },
                )
                Text(
                    "About ${advertisedModes.distinct().size * 6} seconds",
                    style = MaterialTheme.typography.bodySmall,
                )
                if ("gpu" !in advertisedModes) {
                    Text(
                        stringResource(Res.string.ui_gpu_encoding_is_unavailable_on_this_host_9c0ec7),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                val status = when (state.phase) {
                    StreamPerformancePhase.Running -> state.currentMode?.let {
                        "Testing ${it.label} · ${state.completed + 1} of ${state.total}"
                    }
                        ?: "Preparing the test…"
                    StreamPerformancePhase.Restoring -> "Finishing the test…"
                    StreamPerformancePhase.Ready -> "Choose the mode you’d like to use."
                    StreamPerformancePhase.Applying -> "Applying selected mode…"
                    StreamPerformancePhase.Applied -> "${state.appliedMode?.uppercase()} mode applied."
                    StreamPerformancePhase.Cancelled -> "Test cancelled."
                    else -> null
                }
                status?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                if (state.phase == StreamPerformancePhase.Running && state.total > 0) {
                    LinearProgressIndicator(progress = { state.completed.toFloat() / state.total }, modifier = Modifier.fillMaxWidth())
                } else if (state.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (state.results.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(Res.string.ui_mode_5e23ec), Modifier.weight(.65f), style = MaterialTheme.typography.labelSmall)
                        Text(
                            stringResource(Res.string.ui_encode_frame_b86831),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Text(
                            stringResource(Res.string.ui_frames_2c447e),
                            Modifier.weight(.95f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Text(
                            stringResource(Res.string.ui_video_encoded_93b8fe),
                            Modifier.weight(1.4f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    HorizontalDivider()
                    state.results.forEach { result ->
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(result.mode.label, Modifier.weight(.65f), style = MaterialTheme.typography.titleSmall)
                            if (result.error != null) {
                                Text(
                                    result.error,
                                    Modifier.weight(3.35f),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            } else {
                                Text("${comparisonNumber(result.encodeMs ?: 0.0)} ms", Modifier.weight(1f))
                                Text("${comparisonNumber(result.framesPerSecond ?: 0.0)} fps", Modifier.weight(.95f))
                                val duration = result.durationSeconds
                                val videoRate = if (duration != null && duration > 0 && result.videoBytes != null) {
                                    "${comparisonNumber(result.videoBytes / 1_000_000.0 / duration)} MB/s"
                                } else {
                                    "—"
                                }
                                Text(videoRate, Modifier.weight(1.4f))
                            }
                        }
                    }
                }
                if (state.phase == StreamPerformancePhase.Ready) {
                    ConnectedChoiceRow(
                        options = state.results.filter { it.error == null }.map { it.mode.id to it.mode.label },
                        selected = selected,
                        onSelected = { selected = it },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OmarchyTextButton(onClick = { detailsShown = !detailsShown }) { Text(if (detailsShown) "Hide details" else "Details") }
                if (detailsShown) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(Res.string.ui_uses_a_small_test_animation_each_mode_warms_u_e89610),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            stringResource(Res.string.ui_encode_time_is_per_frame_results_measure_enco_f6c4b0),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            stringResource(Res.string.ui_video_encoded_excludes_audio_network_overhead_43305b),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        state.errorDetails?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        state.results.forEach { result ->
                            result.errorDetails?.let { Text("${result.mode.label}: $it", style = MaterialTheme.typography.bodySmall) }
                            if (result.error == null && result.durationSeconds != null && result.videoBytes != null) {
                                Text(
                                    "${result.mode.label}: ${comparisonNumber(result.durationSeconds)} s · " +
                                        "${comparisonNumber(result.videoBytes / 1_000_000.0)} MB encoded",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }
        },
    )
}

private fun comparisonNumber(value: Double): String {
    val hundredths = (value * 100).roundToLong()
    return "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}"
}
