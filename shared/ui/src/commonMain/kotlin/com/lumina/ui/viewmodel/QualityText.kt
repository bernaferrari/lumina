package com.lumina.ui.viewmodel

import com.lumina.domain.model.ColorSpace
import com.lumina.domain.model.StreamQualityPreset
import com.lumina.domain.model.StreamQualityProfile
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_quality_detail
import com.lumina.ui.res.msg_quality_detail_p3
import com.lumina.ui.res.msg_quality_preset_1080p
import com.lumina.ui.res.msg_quality_preset_4k
import com.lumina.ui.res.msg_quality_preset_5k
import com.lumina.ui.res.msg_quality_preset_smart
import com.lumina.ui.res.msg_quality_summary
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText

/** The UI's name for a stream quality preset (the domain model's label is not display copy). */
internal fun qualityProfileLabel(profile: StreamQualityProfile): UiText = when (profile.preset) {
    StreamQualityPreset.AUTO -> uiText(Res.string.msg_quality_preset_smart)
    StreamQualityPreset.BALANCED_1080P -> uiText(Res.string.msg_quality_preset_1080p)
    StreamQualityPreset.SHARP_4K, StreamQualityPreset.WIDE_P3 -> uiText(Res.string.msg_quality_preset_4k)
    StreamQualityPreset.RETINA_5K -> uiText(Res.string.msg_quality_preset_5k)
}

/** "1920×1080 · 12 Mbps · 60 fps", plus " · P3" for wide color. */
internal fun qualityProfileDetail(profile: StreamQualityProfile): UiText = uiText(
    if (profile.colorSpace == ColorSpace.DISPLAY_P3) Res.string.msg_quality_detail_p3 else Res.string.msg_quality_detail,
    profile.resolution.width,
    profile.resolution.height,
    profile.targetBitrateKbps / 1000,
    profile.targetFps,
)

/** "Smart · 1920×1080 · 12 Mbps · 60 fps". */
internal fun qualityProfileSummary(profile: StreamQualityProfile): UiText =
    uiText(Res.string.msg_quality_summary, qualityProfileLabel(profile), qualityProfileDetail(profile))
