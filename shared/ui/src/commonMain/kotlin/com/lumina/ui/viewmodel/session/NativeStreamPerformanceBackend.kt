package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionStreamPerformance
import com.lumina.engine.protocol.ProtocolEngine
import kotlinx.coroutines.delay

/** Keeps one comparison bound to one authenticated engine, including its final restore. */
internal class NativeStreamPerformanceBackend(private val engine: () -> ProtocolEngine?, private val inputAllowed: () -> Boolean) :
    StreamPerformanceBackend {
    private var selectedEngine: ProtocolEngine? = null
    private var selectedGeneration = 0L

    override suspend fun capabilities(): StreamPerformanceCapabilities {
        check(inputAllowed()) { "Performance comparison requires control of this computer." }
        selectedEngine = engine() ?: error("Connect to a computer first.")
        selectedGeneration = selectedEngine!!.sessionGeneration
        val performance = performance()
        return StreamPerformanceCapabilities(
            performance.config(),
            performance.modes.distinct().filter { it == "cpu" || it == "gpu" }
                .map { StreamPerformanceMode(it, if (it == "cpu") "CPU" else "GPU") },
        )
    }

    override suspend fun configure(config: StreamPerformanceConfig): Long {
        check(inputAllowed()) { "Control of this computer is unavailable." }
        val active = currentEngine()
        val before = performance()
        check(config.mode in before.modes) { "This computer does not support ${config.mode.uppercase()} encoding." }
        check(before.config().copy(mode = config.mode) == config) { "Stream settings changed. Start a new comparison." }
        val requested = active.invokeDesktopAction(DesktopCompanionAction("encoder_mode", config.mode)).getOrThrow()
            .streamPerformance ?: error("The computer did not report encoder status.")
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
        check(inputAllowed()) { "Performance comparison requires control of this computer." }
        currentEngine().invokeDesktopAction(DesktopCompanionAction("performance_activity", "start")).getOrThrow()
    }

    override suspend fun endActivity() {
        currentEngine().invokeDesktopAction(DesktopCompanionAction("performance_activity", "stop")).getOrThrow()
    }

    private fun currentEngine(): ProtocolEngine {
        val active = selectedEngine ?: error("Comparison has not started.")
        check(engine() === active) { "The connection changed. Start a new comparison." }
        check(active.sessionGeneration == selectedGeneration) { "The connection changed. Start a new comparison." }
        return active
    }

    private suspend fun performance(): DesktopCompanionStreamPerformance = currentEngine().fetchStreamPerformance().getOrThrow()
}

internal fun DesktopCompanionStreamPerformance.config() = StreamPerformanceConfig(mode, width, height, fps, bitrateKbps)
