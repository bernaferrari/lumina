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
import com.lumina.ui.res.session_perf_mode_detail
import com.lumina.ui.res.session_perf_mode_encoded
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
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
    val l10nCancelTest = stringResource(Res.string.session_cancel_test)
    val l10nClose = stringResource(Res.string.session_close)
    val l10nTestCpuAndGpu = stringResource(Res.string.session_test_cpu_and_gpu_to_compare)
    val l10nTestCpuToMeasure = stringResource(Res.string.session_test_cpu_to_measure_speed_and)
    val l10nAboutSeconds = stringResource(Res.string.session_about_seconds)
    val l10nTestingOf = stringResource(Res.string.session_testing_of)
    val l10nPreparingTheTest = stringResource(Res.string.session_preparing_the_test)
    val l10nFinishingTheTest = stringResource(Res.string.session_finishing_the_test)
    val l10nChooseTheModeYou = stringResource(Res.string.session_choose_the_mode_you_d_like)
    val l10nApplyingSelectedMode = stringResource(Res.string.session_applying_selected_mode)
    val l10nModeApplied = stringResource(Res.string.session_mode_applied)
    val l10nTestCancelled = stringResource(Res.string.session_test_cancelled)
    val l10nMs = stringResource(Res.string.session_ms)
    val l10nFps = stringResource(Res.string.session_fps)
    val l10nMbS = stringResource(Res.string.session_mb_s)
    val l10nHideDetails = stringResource(Res.string.session_hide_details)
    val l10nDetails = stringResource(Res.string.session_details)
    val l10nMbEncoded = stringResource(Res.string.session_mb_encoded)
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
            ) { Text(if (state.busy) l10nCancelTest else l10nClose) }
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
                        l10nTestCpuAndGpu
                    } else {
                        l10nTestCpuToMeasure
                    },
                )
                Text(
                    l10nAboutSeconds.fill(advertisedModes.distinct().size * 6),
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
                        l10nTestingOf.fill(it.label.asString(), state.completed + 1, state.total)
                    }
                        ?: l10nPreparingTheTest
                    StreamPerformancePhase.Restoring -> l10nFinishingTheTest
                    StreamPerformancePhase.Ready -> l10nChooseTheModeYou
                    StreamPerformancePhase.Applying -> l10nApplyingSelectedMode
                    StreamPerformancePhase.Applied -> l10nModeApplied.fill(state.appliedMode?.uppercase())
                    StreamPerformancePhase.Cancelled -> l10nTestCancelled
                    else -> null
                }
                status?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                if (state.phase == StreamPerformancePhase.Running && state.total > 0) {
                    LinearProgressIndicator(progress = { state.completed.toFloat() / state.total }, modifier = Modifier.fillMaxWidth())
                } else if (state.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                state.error?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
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
                            Text(result.mode.label.asString(), Modifier.weight(.65f), style = MaterialTheme.typography.titleSmall)
                            if (result.error != null) {
                                Text(
                                    result.error.asString(),
                                    Modifier.weight(3.35f),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            } else {
                                Text(l10nMs.fill(comparisonNumber(result.encodeMs ?: 0.0)), Modifier.weight(1f))
                                Text(l10nFps.fill(comparisonNumber(result.framesPerSecond ?: 0.0)), Modifier.weight(.95f))
                                val duration = result.durationSeconds
                                val videoRate = if (duration != null && duration > 0 && result.videoBytes != null) {
                                    l10nMbS.fill(comparisonNumber(result.videoBytes / 1_000_000.0 / duration))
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
                        options = state.results.filter { it.error == null }.map { it.mode.id to it.mode.label.asString() },
                        selected = selected,
                        onSelected = { selected = it },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OmarchyTextButton(onClick = { detailsShown = !detailsShown }) { Text(if (detailsShown) l10nHideDetails else l10nDetails) }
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
                        state.errorDetails.forEach { Text(it.asString(), style = MaterialTheme.typography.bodySmall) }
                        state.results.forEach { result ->
                            result.errorDetails.forEach { detail ->
                                Text(
                                    stringResource(Res.string.session_perf_mode_detail, result.mode.label.asString(), detail.asString()),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (result.error == null && result.durationSeconds != null && result.videoBytes != null) {
                                Text(
                                    stringResource(
                                        Res.string.session_perf_mode_encoded,
                                        result.mode.label.asString(),
                                        comparisonNumber(result.durationSeconds),
                                        comparisonNumber(result.videoBytes / 1_000_000.0),
                                    ),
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
