package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.Capability
import com.lumina.domain.model.StreamMetrics
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.quality.AdaptiveQualityController
import com.lumina.engine.quality.AdaptiveQualityLevel
import com.lumina.engine.quality.QualityPreset
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_auto
import com.lumina.ui.res.msg_balanced
import com.lumina.ui.res.msg_data_saver
import com.lumina.ui.res.msg_quality
import com.lumina.ui.res.msg_quality_auto_level
import com.lumina.ui.res.msg_quality_fixed_level
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/**
 * The per-session [AdaptiveQualityController]: live metrics drive it, each
 * level change requests a new stream config and publishes the level and the
 * quality label for the UI.
 */
internal class SessionAdaptiveQuality(
    private val host: SessionHost,
    private val runtime: SessionRuntime,
    internal var nowMillis: () -> Long = TimeSource.Monotonic.markNow().let { origin ->
        { origin.elapsedNow().inWholeMilliseconds }
    },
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
        controller?.let { current ->
            current.setPreset(preset)
            // A mode change can keep the same quality rung, in which case its
            // StateFlow emits nothing. Publish the chosen mode explicitly.
            reduce {
                state.copy(performance = state.performance.copy(streamQualityLabel = qualityLabel(preset, current.level.value)))
            }
        }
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
                nowMillis = nowMillis,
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

    private fun qualityLabel(preset: QualityPreset, level: AdaptiveQualityLevel): UiText {
        val mode =
            when (preset) {
                QualityPreset.AUTO -> uiText(Res.string.msg_auto)
                QualityPreset.QUALITY -> uiText(Res.string.msg_quality)
                QualityPreset.BALANCED -> uiText(Res.string.msg_balanced)
                QualityPreset.LOW_BANDWIDTH -> uiText(Res.string.msg_data_saver)
            }
        return if (preset == QualityPreset.AUTO) {
            uiText(Res.string.msg_quality_auto_level, mode, adaptiveLevelName(level), level.width, level.height)
        } else {
            uiText(Res.string.msg_quality_fixed_level, mode, level.width, level.height)
        }
    }
}
