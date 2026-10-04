package com.lumina.ui.components.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.CodecPreference
import com.lumina.domain.model.FrameRateCap
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.ResolutionCap
import com.lumina.domain.model.StreamQualityPreset
import com.lumina.domain.model.VideoCodec
import com.lumina.ui.res.*
import com.lumina.ui.viewmodel.HomeSettingsState
import org.jetbrains.compose.resources.stringResource

/** Picture & sound page: quality presets, codec and resolution ceilings, and viewer scaling. */
@Composable
internal fun SettingsStreamingPage(
    settings: HomeSettingsState,
    updateSetting: ((LuminaConfig) -> LuminaConfig) -> Unit,
    onStreamQualityChanged: (StreamQualityPreset) -> Unit,
    onHighQualityColorChanged: (Boolean) -> Unit,
    onSmoothScalingChanged: (Boolean) -> Unit,
    onOpenSavedComputers: (() -> Unit)? = null,
    onComparePerformance: (() -> Unit)? = null,
    performanceUnavailableReason: String? = null,
) {
    PictureQualitySettingsGroup(
        settings = settings,
        onStreamQualityChanged = onStreamQualityChanged,
        onHighQualityColorChanged = onHighQualityColorChanged,
        onFrameRateSelected = { fps ->
            val ceiling = when (fps) {
                15 -> FrameRateCap.FPS_15
                30 -> FrameRateCap.FPS_30
                120 -> FrameRateCap.FPS_120
                else -> FrameRateCap.FPS_60
            }
            updateSetting {
                it.copy(
                    streaming = it.streaming.copy(
                        targetFps = fps ?: 60,
                        frameRateLock = fps != null,
                        frameRateCap = ceiling,
                    ),
                )
            }
        },
    )
    var showAdvancedVideo by remember { mutableStateOf(false) }
    SettingsDisclosure(stringResource(Res.string.ux_advanced_video), showAdvancedVideo) { showAdvancedVideo = !showAdvancedVideo }
    if (showAdvancedVideo) {
        SettingsSectionHeader(
            title = "Codec",
            subtitle = "Applied to your next connection.",
        )
        SettingsGroupItem(
            shape = settingsGroupShape(index = 0, count = 1),
        ) {
            SettingsDropdown(
                label = stringResource(Res.string.settings_codec),
                selected = settings.codecPreference,
                options = codecPreferenceOptions(),
                onSelected = { preference ->
                    // A concrete choice also drives the negotiation-preferred codec so it takes
                    // effect on the next session; AUTO falls back to the system default (AV1).
                    val resolvedCodec = preference.toVideoCodec() ?: VideoCodec.AV1
                    updateSetting { config ->
                        config.copy(
                            streaming = config.streaming.copy(
                                codecPreference = preference,
                                preferredCodec = resolvedCodec,
                            ),
                        )
                    }
                },
            )
        }
        SettingsSectionHeader(
            title = "Resolution limit",
            subtitle = "Optional ceiling for slower connections. Applies to your next connection.",
        )
        SettingsGroup {
            SettingsSegmentedRow(
                title = stringResource(Res.string.settings_resolution_cap),
                description = null,
                selected = settings.resolutionCap,
                options = ResolutionCap.entries.map { it to it.label },
                onSelected = { cap ->
                    updateSetting { it.copy(streaming = it.streaming.copy(resolutionCap = cap)) }
                },
            )
        }
    }
    SettingsSectionHeader(
        title = stringResource(Res.string.settings_viewer),
        subtitle = null,
    )
    SettingsToggle(
        title = stringResource(Res.string.settings_smooth),
        description = "Smooth resized sessions. Turn off for pixel-sharp output. Applies immediately.",
        checked = settings.smoothScaling,
        onCheckedChange = onSmoothScalingChanged,
        shape = settingsGroupShape(index = 0, count = 1),
    )
    SettingsSectionHeader(title = "Performance comparison", subtitle = "Try the available encoders on your computer.")
    if (onComparePerformance != null) {
        SettingsActionRow(
            title = "Compare modes",
            description = performanceUnavailableReason ?: "Try each mode for a few seconds, then choose your favorite.",
            enabled = performanceUnavailableReason == null,
            onClick = onComparePerformance,
        )
    } else if (onOpenSavedComputers != null) {
        SettingsActionRow(
            title = "Choose a computer",
            description = "Connect, then open Settings → Picture & sound to compare modes.",
            onClick = onOpenSavedComputers,
        )
    } else {
        SettingsGroupItem {
            SettingsRowText(
                title = "Run it during a session",
                description = "Connect to a computer, then open Settings → Picture & sound to compare modes.",
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun PictureQualitySettingsGroup(
    settings: HomeSettingsState,
    onStreamQualityChanged: (StreamQualityPreset) -> Unit,
    onHighQualityColorChanged: (Boolean) -> Unit,
    onFrameRateSelected: (Int?) -> Unit,
) {
    SettingsSectionHeader(
        title = stringResource(Res.string.settings_picture_quality),
        subtitle = "${qualitySummary(settings)}. Applies to your next connection.",
    )
    SettingsGroup {
        SettingsSegmentedRow(
            title = "Resolution",
            description = "Smart adapts to the connection.",
            options = listOf(
                StreamQualityPreset.AUTO to "Smart",
                StreamQualityPreset.BALANCED_1080P to "1080p",
                StreamQualityPreset.SHARP_4K to "4K",
                StreamQualityPreset.RETINA_5K to "5K",
            ),
            selected = if (settings.streamQualityPreset ==
                StreamQualityPreset.WIDE_P3
            ) {
                StreamQualityPreset.SHARP_4K
            } else {
                settings.streamQualityPreset
            },
            onSelected = onStreamQualityChanged,
        )
        SettingsSegmentedRow(
            title = "Frame rate",
            description = "Frames per second. Auto adjusts up to 60.",
            options = listOf(null to "Auto", 15 to "15", 30 to "30", 60 to "60", 120 to "120"),
            selected = if (settings.frameRateLock) minOf(settings.targetFps, settings.frameRateCap.fps) else null,
            onSelected = onFrameRateSelected,
        )
        SettingsToggle(
            title = stringResource(Res.string.settings_high_color),
            description = "Wide color on supported displays. Uses more bandwidth.",
            checked = settings.highQualityColor,
            onCheckedChange = onHighQualityColorChanged,
        )
    }
}

private fun qualitySummary(settings: HomeSettingsState): String {
    val quality = when (settings.streamQualityPreset) {
        StreamQualityPreset.AUTO -> "Adjusts automatically"
        StreamQualityPreset.BALANCED_1080P -> "Balanced 1080p"
        StreamQualityPreset.SHARP_4K -> "Sharper 4K"
        StreamQualityPreset.RETINA_5K -> "Maximum detail"
        StreamQualityPreset.WIDE_P3 -> "Sharper 4K · Wide color"
    }
    return if (settings.resolutionCap == ResolutionCap.NATIVE) quality else "$quality · ${settings.resolutionCap.label} maximum"
}

private fun codecPreferenceOptions(): List<Pair<CodecPreference, String>> = listOf(
    CodecPreference.AUTO to "Auto (recommended)",
    CodecPreference.H265 to "H265",
    CodecPreference.H264 to "H264",
    CodecPreference.AV1 to "AV1",
    CodecPreference.VP9 to "VP9",
)
