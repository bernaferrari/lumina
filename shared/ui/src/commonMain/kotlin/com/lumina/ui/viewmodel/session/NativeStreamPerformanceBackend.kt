package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionStreamPerformance
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_control_of_this_computer_is_unavailable
import com.lumina.ui.res.msg_cpu
import com.lumina.ui.res.msg_gpu
import com.lumina.ui.res.msg_performance_comparison_requires_control_of_this
import com.lumina.ui.res.msg_stream_settings_changed_start_a_new
import com.lumina.ui.res.msg_the_connection_changed_start_a_new
import com.lumina.ui.res.msg_this_computer_does_not_support_encoding
import com.lumina.ui.text.uiText
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps one comparison bound to one authenticated engine, including its final restore. */
internal class NativeStreamPerformanceBackend(
    private val engine: () -> ProtocolEngine?,
    private val inputAllowed: () -> Boolean,
    private val configureTimeoutMs: Long = 15_000L,
) : StreamPerformanceBackend {
    private var selectedEngine: ProtocolEngine? = null
    private var selectedGeneration = 0L

    override suspend fun capabilities(): StreamPerformanceCapabilities {
        check(inputAllowed()) { uiText(Res.string.msg_performance_comparison_requires_control_of_this) }
        val active = engine() ?: error("Connect to a computer first.")
        selectedEngine = active
        selectedGeneration = active.sessionGeneration
        val performance = performance()
        return StreamPerformanceCapabilities(
            performance.config(),
            performance.modes.distinct().filter { it == "cpu" || it == "gpu" }
                .map { StreamPerformanceMode(it, if (it == "cpu") uiText(Res.string.msg_cpu) else uiText(Res.string.msg_gpu)) },
        )
    }

    override suspend fun configure(config: StreamPerformanceConfig): Long {
        check(inputAllowed()) { uiText(Res.string.msg_control_of_this_computer_is_unavailable) }
        val active = currentEngine()
        val before = performance()
        check(config.mode in before.modes) { uiText(Res.string.msg_this_computer_does_not_support_encoding, config.mode.uppercase()) }
        check(before.config().copy(mode = config.mode) == config) { uiText(Res.string.msg_stream_settings_changed_start_a_new) }
        val requested = active.invokeDesktopAction(DesktopCompanionAction("encoder_mode", config.mode)).getOrThrow()
            .streamPerformance ?: error("The computer did not report encoder status.")
        suspend fun waitForGeneration(): Long {
            var current = requested
            while (true) {
                currentEngine()
                current.error?.let { error(it) }
                if (current.mode == config.mode && current.generation > before.generation) {
                    return current.generation
                }
                delay(100)
                current = performance()
            }
        }
        val appliedGeneration = withTimeoutOrNull(configureTimeoutMs) { waitForGeneration() }
        return appliedGeneration
            ?: error("Timed out waiting for the computer to apply the ${config.mode.uppercase()} encoder.")
    }

    override suspend fun sample(): StreamPerformanceSample {
        val performance = performance()
        performance.error?.let { error(it) }
        return StreamPerformanceSample(
            mode = performance.mode,
            generation = performance.generation,
            elapsedUs = performance.elapsedUs,
            encodedFrames = performance.encodedFrames,
            videoBytes = performance.encodedBytes,
            encodeTimeUs = performance.encodeTimeUs,
        )
    }

    override suspend fun beginActivity() {
        check(inputAllowed()) { uiText(Res.string.msg_performance_comparison_requires_control_of_this) }
        currentEngine().invokeDesktopAction(DesktopCompanionAction("performance_activity", "start")).getOrThrow()
    }

    override suspend fun endActivity() {
        currentEngine().invokeDesktopAction(DesktopCompanionAction("performance_activity", "stop")).getOrThrow()
    }

    private fun currentEngine(): ProtocolEngine {
        val active = selectedEngine ?: error("Comparison has not started.")
        check(engine() === active) { uiText(Res.string.msg_the_connection_changed_start_a_new) }
        check(active.sessionGeneration == selectedGeneration) { uiText(Res.string.msg_the_connection_changed_start_a_new) }
        return active
    }

    private suspend fun performance(): DesktopCompanionStreamPerformance = currentEngine().fetchStreamPerformance().getOrThrow()
}

internal fun DesktopCompanionStreamPerformance.config() = StreamPerformanceConfig(mode, width, height, fps, bitrateKbps)
