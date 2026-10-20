package com.lumina.ui.viewmodel.session

import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_couldn_t_apply_the_selected_mode
import com.lumina.ui.res.msg_no_changing_frames_were_measured_try
import com.lumina.ui.res.msg_no_mode_could_be_measured_try
import com.lumina.ui.res.msg_restore_previous_mode
import com.lumina.ui.res.msg_stop_test_animation
import com.lumina.ui.res.msg_the_computer_did_not_confirm_the
import com.lumina.ui.res.msg_the_computer_did_not_confirm_the_2
import com.lumina.ui.res.msg_the_computer_did_not_confirm_this
import com.lumina.ui.res.msg_the_computer_did_not_respond_in
import com.lumina.ui.res.msg_the_test_couldn_t_finish_try
import com.lumina.ui.res.msg_this_computer_does_not_offer_performance
import com.lumina.ui.res.msg_this_mode_couldn_t_be_tested
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal data class StreamPerformanceMode(val id: String, val label: UiText)

internal data class StreamPerformanceConfig(val mode: String, val width: Int, val height: Int, val fps: Int, val bitrateKbps: Int)

internal data class StreamPerformanceCapabilities(val config: StreamPerformanceConfig, val modes: List<StreamPerformanceMode>)

/** Encoded host video payload counters. Delivery, headers, audio, and retransmissions are excluded. */
internal data class StreamPerformanceSample(
    val mode: String,
    val generation: Long,
    val elapsedUs: Long,
    val encodedFrames: Long,
    val videoBytes: Long,
    val encodeTimeUs: Long,
)

internal interface StreamPerformanceBackend {
    suspend fun capabilities(): StreamPerformanceCapabilities

    /** Returns the acknowledged encoder generation; failure must throw. */
    suspend fun configure(config: StreamPerformanceConfig): Long
    suspend fun sample(): StreamPerformanceSample
    suspend fun beginActivity() = Unit
    suspend fun endActivity() = Unit
}

internal data class StreamPerformanceResult(
    val mode: StreamPerformanceMode,
    val framesPerSecond: Double? = null,
    val encodeMs: Double? = null,
    val videoBytes: Long? = null,
    val durationSeconds: Double? = null,
    val error: UiText? = null,
    /** Technical lines behind Details: the computer's own messages and which step failed. */
    val errorDetails: List<UiText> = emptyList(),
)

internal enum class StreamPerformancePhase { Idle, Running, Restoring, Ready, Applying, Applied, Cancelled, Failed }

internal data class StreamPerformanceState(
    val phase: StreamPerformancePhase = StreamPerformancePhase.Idle,
    val currentMode: StreamPerformanceMode? = null,
    val completed: Int = 0,
    val total: Int = 0,
    val results: List<StreamPerformanceResult> = emptyList(),
    val originalConfig: StreamPerformanceConfig? = null,
    val appliedMode: String? = null,
    val error: UiText? = null,
    val errorDetails: List<UiText> = emptyList(),
) {
    val busy: Boolean get() = phase in setOf(
        StreamPerformancePhase.Running,
        StreamPerformancePhase.Restoring,
        StreamPerformancePhase.Applying,
    )
}

/** Runs real, bounded trials and restores the original configuration before offering a choice. */
internal class StreamPerformanceComparison(
    private val scope: CoroutineScope,
    private val backend: StreamPerformanceBackend,
    private val trialMs: Long = 5_000,
    private val warmupMs: Long = 1_000,
    private val transitionTimeoutMs: Long = 5_000,
) {
    private val mutableState = MutableStateFlow(StreamPerformanceState())
    val state: StateFlow<StreamPerformanceState> = mutableState.asStateFlow()
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            mutableState.value = StreamPerformanceState(phase = StreamPerformancePhase.Running)
            var original: StreamPerformanceConfig? = null
            var activityRequested = false
            var phase = StreamPerformancePhase.Ready
            var failure: UiText? = null
            var failureDetails: List<UiText> = emptyList()
            try {
                val capabilities = withTimeout(transitionTimeoutMs) { backend.capabilities() }
                original = capabilities.config
                if (capabilities.modes.isEmpty()) {
                    throw PerformanceTestException(
                        uiText(Res.string.msg_this_computer_does_not_offer_performance),
                    )
                }
                mutableState.value = mutableState.value.copy(originalConfig = original, total = capabilities.modes.size)
                activityRequested = true
                withTimeout(transitionTimeoutMs) { backend.beginActivity() }
                for (mode in capabilities.modes.distinctBy { it.id }) {
                    mutableState.value = mutableState.value.copy(currentMode = mode)
                    val result = try {
                        measure(mode, original)
                    } catch (error: TimeoutCancellationException) {
                        StreamPerformanceResult(mode, error = uiText(Res.string.msg_the_computer_did_not_confirm_this))
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        StreamPerformanceResult(
                            mode,
                            error = uiText(Res.string.msg_this_mode_couldn_t_be_tested),
                            errorDetails = listOfNotNull(error.detail()),
                        )
                    }
                    mutableState.value = mutableState.value.copy(
                        completed = mutableState.value.completed + 1,
                        results = mutableState.value.results + result,
                    )
                }
                if (mutableState.value.results.none { it.error == null }) {
                    phase = StreamPerformancePhase.Failed
                    failure = uiText(Res.string.msg_no_mode_could_be_measured_try)
                }
            } catch (error: TimeoutCancellationException) {
                phase = StreamPerformancePhase.Failed
                failure = uiText(Res.string.msg_the_computer_did_not_respond_in)
                failureDetails = listOfNotNull(error.detail())
            } catch (error: CancellationException) {
                phase = StreamPerformancePhase.Cancelled
            } catch (error: Exception) {
                phase = StreamPerformancePhase.Failed
                failure = uiText(Res.string.msg_the_test_couldn_t_finish_try)
                failureDetails = listOfNotNull(error.detail())
            } finally {
                if (original != null) {
                    mutableState.value = mutableState.value.copy(phase = StreamPerformancePhase.Restoring, currentMode = null)
                    val restoreFailure = restore(original)
                    if (restoreFailure != null) {
                        phase = StreamPerformancePhase.Failed
                        failure = uiText(Res.string.msg_the_test_couldn_t_finish_try)
                        failureDetails = failureDetails + uiText(Res.string.msg_restore_previous_mode, restoreFailure)
                    }
                }
                if (activityRequested) {
                    val activityFailure = withContext(NonCancellable) {
                        try {
                            withTimeout(transitionTimeoutMs) { backend.endActivity() }
                            null
                        } catch (error: Exception) {
                            error.message?.let(::verbatim) ?: uiText(Res.string.msg_the_computer_did_not_confirm_the)
                        }
                    }
                    if (activityFailure != null) {
                        phase = StreamPerformancePhase.Failed
                        failure = uiText(Res.string.msg_the_test_couldn_t_finish_try)
                        failureDetails = failureDetails + uiText(Res.string.msg_stop_test_animation, activityFailure)
                    }
                }
                mutableState.value = mutableState.value.copy(
                    phase = phase,
                    currentMode = null,
                    error = failure,
                    errorDetails = failureDetails,
                )
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    suspend fun stop() {
        job?.cancelAndJoin()
    }

    fun apply(modeId: String) {
        val previous = mutableState.value
        val config = previous.originalConfig ?: return
        if (previous.phase != StreamPerformancePhase.Ready || previous.results.none { it.mode.id == modeId && it.error == null }) return
        if (job?.isActive == true) return
        job = scope.launch {
            mutableState.value = previous.copy(phase = StreamPerformancePhase.Applying, error = null, errorDetails = emptyList())
            try {
                withTimeout(transitionTimeoutMs) { backend.configure(config.copy(mode = modeId)) }
                mutableState.value = previous.copy(phase = StreamPerformancePhase.Applied, appliedMode = modeId)
            } catch (error: Exception) {
                val restoreFailure = restore(config)
                mutableState.value = previous.copy(
                    phase = if (restoreFailure == null && error is CancellationException && error !is TimeoutCancellationException) {
                        StreamPerformancePhase.Cancelled
                    } else {
                        StreamPerformancePhase.Failed
                    },
                    error = if (restoreFailure != null) {
                        uiText(Res.string.msg_the_test_couldn_t_finish_try)
                    } else if (error is CancellationException && error !is TimeoutCancellationException) {
                        null
                    } else {
                        uiText(Res.string.msg_couldn_t_apply_the_selected_mode)
                    },
                    errorDetails = listOfNotNull(
                        restoreFailure?.let {
                            uiText(Res.string.msg_restore_previous_mode, it)
                        } ?: error.detail(),
                    ),
                )
            }
        }
    }

    private suspend fun measure(mode: StreamPerformanceMode, original: StreamPerformanceConfig): StreamPerformanceResult {
        val generation = withTimeout(transitionTimeoutMs) { backend.configure(original.copy(mode = mode.id)) }
        matchingSample(mode.id, generation)
        delay(warmupMs)
        val before = matchingSample(mode.id, generation)
        delay(trialMs)
        val after = matchingSample(mode.id, generation)
        val elapsed = after.elapsedUs - before.elapsedUs
        val frames = after.encodedFrames - before.encodedFrames
        val bytes = after.videoBytes - before.videoBytes
        val encodeTime = after.encodeTimeUs - before.encodeTimeUs
        if (elapsed <= 0 || frames <= 0 || bytes < 0 || encodeTime < 0) {
            throw PerformanceTestException(uiText(Res.string.msg_no_changing_frames_were_measured_try))
        }
        return StreamPerformanceResult(
            mode = mode,
            framesPerSecond = frames * 1_000_000.0 / elapsed,
            encodeMs = encodeTime / (frames * 1_000.0),
            videoBytes = bytes,
            durationSeconds = elapsed / 1_000_000.0,
        )
    }

    private suspend fun matchingSample(mode: String, generation: Long): StreamPerformanceSample = withTimeout(transitionTimeoutMs) {
        while (true) {
            val sample = backend.sample()
            if (sample.mode == mode && sample.generation == generation) return@withTimeout sample
            delay(100)
        }
        @Suppress("UNREACHABLE_CODE")
        error("No matching sample")
    }

    private suspend fun restore(config: StreamPerformanceConfig): UiText? = withContext(NonCancellable) {
        try {
            withTimeout(transitionTimeoutMs) { backend.configure(config) }
            null
        } catch (error: Exception) {
            error.message?.let(::verbatim) ?: uiText(Res.string.msg_the_computer_did_not_confirm_the_2)
        }
    }
}

/** A comparison step that failed for a reason Lumina words itself. */
internal class PerformanceTestException(val text: UiText) : IllegalStateException(text.toString())

/** The detail line for a failed step: Lumina's own reason, or the computer's message as it came. */
private fun Throwable.detail(): UiText? = (this as? PerformanceTestException)?.text ?: message?.let(::verbatim)
