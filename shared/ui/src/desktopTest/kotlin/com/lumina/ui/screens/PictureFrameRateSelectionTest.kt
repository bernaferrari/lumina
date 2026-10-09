package com.lumina.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.FrameRateCap
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.StreamingSettings
import com.lumina.ui.components.settings.SettingsStreamingPage
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.HomeSettingsState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalComposeUiApi::class)
class PictureFrameRateSelectionTest {
    @Test
    fun choosing120FpsRequests120Fps() {
        val saved = choose("120")
        assertEquals(120, StreamQualityProfiles.resolve(saved.streaming).targetFps)
        assertEquals(120, StreamQualityProfiles.clientCapability(saved.streaming).maxFps)
    }

    @Test
    fun choosing60FpsReplacesThePrevious15FpsLimit() {
        val saved = choose("60", LuminaConfig(streaming = StreamingSettings(frameRateCap = FrameRateCap.FPS_15)))
        assertEquals(60, StreamQualityProfiles.resolve(saved.streaming).targetFps)
    }

    @Test
    fun autoAllowsFrameRateAdaptationInsteadOfKeepingThePrevious120FpsLock() {
        val saved = choose("Auto", LuminaConfig(streaming = StreamingSettings(targetFps = 120, frameRateCap = FrameRateCap.FPS_120)))
        assertFalse(saved.streaming.frameRateLock)
        assertEquals(60, StreamQualityProfiles.resolve(saved.streaming).targetFps)
    }

    private fun choose(label: String, initial: LuminaConfig = LuminaConfig()): LuminaConfig {
        var saved = initial
        val scene = ImageComposeScene(1100, 1800, Density(1f)) {
            LuminaTheme {
                Column(Modifier.widthIn(max = 680.dp)) {
                    SettingsStreamingPage(
                        settings = HomeSettingsState(
                            targetFps = initial.streaming.targetFps,
                            frameRateLock = initial.streaming.frameRateLock,
                            frameRateCap = initial.streaming.frameRateCap,
                        ),
                        updateSetting = { transform -> saved = transform(saved) },
                        onStreamQualityChanged = {},
                        onHighQualityColorChanged = {},
                        onSmoothScalingChanged = {},
                    )
                }
            }
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render().close()
            // Resolution also offers "Auto"; the frame-rate row is the later one.
            val choice = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .last { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text in setOf(label, "$label fps") } &&
                        node.config.getOrNull(SemanticsActions.OnClick) != null
                }
            choice.config[SemanticsActions.OnClick].action!!.invoke()
            return saved
        } finally {
            scene.close()
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
}
