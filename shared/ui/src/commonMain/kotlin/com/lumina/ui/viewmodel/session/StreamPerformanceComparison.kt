package com.lumina.ui.viewmodel.session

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

internal data class StreamPerformanceMode(val id: String, val label: String)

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
    val error: String? = null,
    val errorDetails: String? = null,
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
    val error: String? = null,
    val errorDetails: String? = null,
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
            var failure: String? = null
            var failureDetails: String? = null
            try {
                val capabilities = withTimeout(transitionTimeoutMs) { backend.capabilities() }
                original = capabilities.config
                require(capabilities.modes.isNotEmpty()) { "This computer does not offer performance comparison." }
                mutableState.value = mutableState.value.copy(originalConfig = original, total = capabilities.modes.size)
                activityRequested = true
                withTimeout(transitionTimeoutMs) { backend.beginActivity() }
                for (mode in capabilities.modes.distinctBy { it.id }) {
                    mutableState.value = mutableState.value.copy(currentMode = mode)
                    val result = try {
                        measure(mode, original)
                    } catch (error: TimeoutCancellationException) {
                        StreamPerformanceResult(mode, error = "The computer did not confirm this mode in time.")
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        StreamPerformanceResult(mode, error = "This mode couldn’t be tested.", errorDetails = error.message)
                    }
                    mutableState.value = mutableState.value.copy(
                        completed = mutableState.value.completed + 1,
                        results = mutableState.value.results + result,
                    )
                }
                if (mutableState.value.results.none { it.error == null }) {
                    phase = StreamPerformancePhase.Failed
                    failure = "No mode could be measured. Try again."
                }
            } catch (error: TimeoutCancellationException) {
                phase = StreamPerformancePhase.Failed
                failure = "The computer did not respond in time."
                failureDetails = error.message
            } catch (error: CancellationException) {
                phase = StreamPerformancePhase.Cancelled
            } catch (error: Exception) {
                phase = StreamPerformancePhase.Failed
                failure = "The test couldn’t finish. Try again."
                failureDetails = error.message
            } finally {
                if (original != null) {
                    mutableState.value = mutableState.value.copy(phase = StreamPerformancePhase.Restoring, currentMode = null)
                    val restoreFailure = restore(original)
                    if (restoreFailure != null) {
                        phase = StreamPerformancePhase.Failed
                        failure = "The test couldn’t finish. Try again."
                        failureDetails = listOfNotNull(failureDetails, "Restore previous mode: $restoreFailure").joinToString("\n")
                    }
                }
                if (activityRequested) {
                    val activityFailure = withContext(NonCancellable) {
                        try {
                            withTimeout(transitionTimeoutMs) { backend.endActivity() }
                            null
                        } catch (error: Exception) {
                            error.message ?: "The computer did not confirm the test animation stopped."
                        }
                    }
                    if (activityFailure != null) {
                        phase = StreamPerformancePhase.Failed
                        failure = "The test couldn’t finish. Try again."
                        failureDetails = listOfNotNull(failureDetails, "Stop test animation: $activityFailure").joinToString("\n")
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
            mutableState.value = previous.copy(phase = StreamPerformancePhase.Applying, error = null, errorDetails = null)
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
                        "The test couldn’t finish. Try again."
                    } else if (error is CancellationException && error !is TimeoutCancellationException) {
                        null
                    } else {
                        "Couldn’t apply the selected mode. Try again."
                    },
                    errorDetails = restoreFailure?.let { "Restore previous mode: $it" } ?: error.message,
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
        require(elapsed > 0 && frames > 0 && bytes >= 0 && encodeTime >= 0) {
            "No changing frames were measured. Try again."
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

    private suspend fun restore(config: StreamPerformanceConfig): String? = withContext(NonCancellable) {
        try {
            withTimeout(transitionTimeoutMs) { backend.configure(config) }
            null
        } catch (error: Exception) {
            error.message ?: "The computer did not confirm the settings."
        }
    }
}
