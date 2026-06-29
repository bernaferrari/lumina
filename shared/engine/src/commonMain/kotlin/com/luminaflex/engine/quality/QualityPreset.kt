package com.luminaflex.engine.quality

/**
 * User-facing quality presets for [AdaptiveQualityController].
 *
 * - [AUTO]: continuous adaptation across the full quality ladder. The
 *   controller steps down on degradation and climbs back after sustained
 *   stable conditions, up to [AdaptiveQualityLevel.EXCELLENT].
 * - [QUALITY], [BALANCED], [LOW_BANDWIDTH]: manual presets that *freeze* the
 *   stream at a fixed quality level. No adaptation is performed while a manual
 *   preset is active — the controller locks to the preset's level regardless of
 *   network conditions.
 */
enum class QualityPreset {
    AUTO,
    BALANCED,
    QUALITY,
    LOW_BANDWIDTH,
}
