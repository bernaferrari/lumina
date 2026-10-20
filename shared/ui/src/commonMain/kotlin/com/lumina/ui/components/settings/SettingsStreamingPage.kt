package com.lumina.ui.components.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
    val l10nTryEachModeFor = stringResource(Res.string.settings_try_each_mode_for_a_few)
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
            title = stringResource(Res.string.session_diagnostic_label_codec),
            subtitle = stringResource(Res.string.ui_applied_to_your_next_connection_47620e),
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
            title = stringResource(Res.string.ui_resolution_limit_f7417c),
            subtitle = stringResource(Res.string.ui_optional_ceiling_for_slower_connections__3d618d),
        )
        SettingsGroup {
            SettingsSegmentedRow(
                title = stringResource(Res.string.settings_resolution_cap),
                description = null,
                selected = settings.resolutionCap,
                options = ResolutionCap.entries.map { it to it.localizedLabel() },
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
        description = stringResource(Res.string.ui_soften_a_resized_picture_turn_off_for_pi_fe9b3c),
        checked = settings.smoothScaling,
        onCheckedChange = onSmoothScalingChanged,
        shape = settingsGroupShape(index = 0, count = 1),
    )
    SettingsSectionHeader(title = stringResource(Res.string.ui_sound_46124e), subtitle = null)
    SettingsToggle(
        title = stringResource(Res.string.ui_computer_sound_973abb),
        description = stringResource(Res.string.ui_play_the_other_computer_s_sound_on_this__b2eedd),
        checked = settings.computerSound,
        onCheckedChange = { on -> updateSetting { it.copy(features = it.features.copy(sessionAudio = on)) } },
        shape = settingsGroupShape(index = 0, count = 1),
    )
    // Comparing modes needs a live session, so it only appears during one.
    if (onComparePerformance != null) {
        SettingsSectionHeader(
            title = stringResource(Res.string.ui_performance_442ade),
            subtitle = stringResource(Res.string.ui_try_each_encoder_on_this_connection_eca022),
        )
        SettingsActionRow(
            title = stringResource(Res.string.ui_compare_modes_195e36),
            description = performanceUnavailableReason ?: l10nTryEachModeFor,
            enabled = performanceUnavailableReason == null,
            onClick = onComparePerformance,
        )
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
        subtitle = stringResource(Res.string.aui_picture_quality_summary, qualitySummary(settings)),
    )
    SettingsGroup {
        SettingsSegmentedRow(
            title = stringResource(Res.string.session_diagnostic_label_resolution),
            description = stringResource(Res.string.ui_auto_follows_the_connection_5c8af6),
            options = listOf(
                StreamQualityPreset.AUTO to stringResource(Res.string.aui_auto),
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
            title = stringResource(Res.string.ui_frame_rate_68e19e),
            description = stringResource(Res.string.ui_frames_per_second_auto_adjusts_up_to_60_2fc13b),
            options = listOf(null to stringResource(Res.string.aui_auto), 15 to "15", 30 to "30", 60 to "60", 120 to "120"),
            selected = if (settings.frameRateLock) minOf(settings.targetFps, settings.frameRateCap.fps) else null,
            onSelected = onFrameRateSelected,
        )
        SettingsToggle(
            title = stringResource(Res.string.settings_high_color),
            description = stringResource(Res.string.ui_wide_color_on_supported_displays_uses_mo_ab552d),
            checked = settings.highQualityColor,
            onCheckedChange = onHighQualityColorChanged,
        )
    }
}

@Composable
private fun qualitySummary(settings: HomeSettingsState): String {
    val quality = stringResource(
        when (settings.streamQualityPreset) {
            StreamQualityPreset.AUTO -> Res.string.aui_quality_auto
            StreamQualityPreset.BALANCED_1080P -> Res.string.aui_quality_balanced_1080p
            StreamQualityPreset.SHARP_4K -> Res.string.aui_quality_sharp_4k
            StreamQualityPreset.RETINA_5K -> Res.string.aui_quality_retina_5k
            StreamQualityPreset.WIDE_P3 -> Res.string.aui_quality_wide_p3
        },
    )
    return if (settings.resolutionCap == ResolutionCap.NATIVE) {
        quality
    } else {
        stringResource(Res.string.aui_quality_with_cap, quality, settings.resolutionCap.localizedLabel())
    }
}

/** The ceiling's name: "Native" is Lumina's copy; the others are resolutions. */
@Composable
private fun ResolutionCap.localizedLabel(): String =
    if (this == ResolutionCap.NATIVE) stringResource(Res.string.aui_resolution_native) else label

@Composable
private fun codecPreferenceOptions(): List<Pair<CodecPreference, String>> = listOf(
    CodecPreference.AUTO to stringResource(Res.string.aui_codec_auto_recommended),
    CodecPreference.H265 to "H265",
    CodecPreference.H264 to "H264",
    CodecPreference.AV1 to "AV1",
    CodecPreference.VP9 to "VP9",
)
