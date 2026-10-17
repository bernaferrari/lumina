package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.Capability
import com.lumina.domain.model.StreamMetrics
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.quality.AdaptiveQualityController
import com.lumina.engine.quality.AdaptiveQualityLevel
import com.lumina.engine.quality.QualityPreset
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * The per-session [AdaptiveQualityController]: live metrics drive it, each
 * level change requests a new stream config and publishes the level and the
 * quality label for the UI.
 */
internal class SessionAdaptiveQuality(
    private val host: SessionHost,
    private val runtime: SessionRuntime,
    private val comparisonBusy: () -> Boolean,
) {
    private var controller: AdaptiveQualityController? = null
    private var levelJob: Job? = null

    @Volatile
    private var delivery: SessionStreamConfigDelivery? = null
    private val levelSink = MutableStateFlow(AdaptiveQualityLevel.EXCELLENT)

    /** Current adaptive quality rung (EXCELLENT→CRITICAL), driven by [AdaptiveQualityController]. */
    val level: StateFlow<AdaptiveQualityLevel> = levelSink.asStateFlow()
    private val presetSink = MutableStateFlow(QualityPreset.AUTO)

    /** User-selected preset. AUTO adapts to the network; the others freeze the level. */
    val preset: StateFlow<QualityPreset> = presetSink.asStateFlow()

    /** Selects a quality preset. AUTO adapts to the network; the others freeze the level. */
    fun setPreset(preset: QualityPreset) = host.intent {
        presetSink.value = preset
        controller?.setPreset(preset)
    }

    fun updateMetrics(metrics: StreamMetrics) {
        controller?.updateMetrics(metrics)
    }

    /**
     * Builds the controller for [protocolEngine]. Bridge sessions, or sessions
     * with adaptive quality disabled, get no controller and keep the default level.
     */
    fun setup(protocolEngine: ProtocolEngine, ceiling: Capability, adaptiveEnabled: Boolean, lockFrameRate: Boolean): Boolean {
        stop()
        if (!adaptiveEnabled) return false
        val delivery = SessionStreamConfigDelivery(
            scope = runtime.scope,
            engine = protocolEngine,
            isCurrentSession = { !runtime.closed && runtime.engine === protocolEngine },
            isPaused = comparisonBusy,
        )
        this.delivery = delivery
        val requestConfig: (Int, Int, Int, Int) -> Unit = { bitrateKbps, maxFps, maxWidth, maxHeight ->
            delivery.request(
                SessionStreamConfig(
                    maxWidth = minOf(maxWidth, ceiling.maxResolution.width),
                    maxHeight = minOf(maxHeight, ceiling.maxResolution.height),
                    bitrateKbps = minOf(bitrateKbps, ceiling.targetBitrateKbps),
                    maxFps = if (lockFrameRate) ceiling.maxFps else minOf(maxFps, ceiling.maxFps),
                    colorSpace = ceiling.colorSpace.name,
                ),
            )
        }
        val controller =
            AdaptiveQualityController(
                initialPreset = presetSink.value,
                onConfigChange = requestConfig,
            )
        this.controller = controller
        levelJob =
            runtime.scope.launch {
                controller.level.collect { level ->
                    if (runtime.closed || this@SessionAdaptiveQuality.controller !== controller) return@collect
                    levelSink.value = level
                    host.intent {
                        if (runtime.closed || this@SessionAdaptiveQuality.controller !== controller) return@intent
                        reduce {
                            state.copy(
                                performance = state.performance.copy(
                                    streamQualityLabel = qualityLabel(controller.currentPreset(), level),
                                ),
                            )
                        }
                    }
                }
            }
        // Initial manual presets use the same owned delivery/retry path as
        // subsequent changes. AUTO begins at the negotiated configuration.
        if (controller.currentPreset() != QualityPreset.AUTO) {
            val level = controller.level.value
            requestConfig(level.bitrateKbps, level.maxFps, level.width, level.height)
        }
        return true
    }

    fun stop() {
        delivery?.retire()
        delivery = null
        levelJob?.cancel()
        levelJob = null
        controller = null
    }

    /** Stops config delivery at once, ahead of the serialized teardown that calls [stop]. */
    fun retireDelivery() {
        delivery?.retire()
    }

    /** Close-path: stop following the level without touching the delivery the snapshot intent retires. */
    fun cancelLevelJob() {
        levelJob?.cancel()
        levelJob = null
    }

    fun resetLevel() {
        levelSink.value = AdaptiveQualityLevel.EXCELLENT
    }

    private fun qualityLabel(preset: QualityPreset, level: AdaptiveQualityLevel): String {
        val dims = "${level.width}×${level.height}"
        val mode =
            when (preset) {
                QualityPreset.AUTO -> "Auto"
                QualityPreset.QUALITY -> "Quality"
                QualityPreset.BALANCED -> "Balanced"
                QualityPreset.LOW_BANDWIDTH -> "Data Saver"
            }
        return if (preset == QualityPreset.AUTO) "$mode · ${level.name} ($dims)" else "$mode · $dims"
    }
}
