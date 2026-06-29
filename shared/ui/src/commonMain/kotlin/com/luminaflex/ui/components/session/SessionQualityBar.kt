@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.luminaflex.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.quality.AdaptiveQualityLevel
import com.luminaflex.engine.quality.QualityPreset
import com.luminaflex.ui.theme.LuminaExpressiveMotion

/**
 * Quality preset selector for the session. Mirrors [com.luminaflex.ui.components.LuminaViewportPresetBar]:
 * a floating glass surface with [FilterChip]s. In Auto mode a small badge shows the
 * live adaptive level (Excellent…Critical) so users see the stream react to bad Wi-Fi.
 *
 * Wired to [com.luminaflex.ui.viewmodel.SessionViewModel.adaptiveQualityLevel] /
 * [com.luminaflex.ui.viewmodel.SessionViewModel.qualityPreset].
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SessionQualityBar(
    preset: QualityPreset,
    level: AdaptiveQualityLevel,
    onPresetSelected: (QualityPreset) -> Unit,
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    val spatialSpec = LuminaExpressiveMotion.defaultSpatialSpec<IntOffset>()
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(spatialSpec) { it / 2 } + fadeIn(effectsSpec),
        exit = slideOutVertically(spatialSpec) { it / 2 } + fadeOut(effectsSpec),
        modifier = modifier,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
            tonalElevation = 4.dp,
            shadowElevation = 8.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        ) {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                QUALITY_PRESETS.forEach { option ->
                    FilterChip(
                        selected = preset == option,
                        onClick = { onPresetSelected(option) },
                        label = {
                            Text(
                                text = option.displayLabel(),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                    )
                }
                if (preset == QualityPreset.AUTO) {
                    QualityLevelBadge(level)
                }
            }
        }
    }
}

@Composable
private fun QualityLevelBadge(level: AdaptiveQualityLevel) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = level.containerColor(),
        contentColor = level.contentColor(),
    ) {
        Text(
            text = level.displayLabel(),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** Display order for the selector: Auto, Quality, Balanced, Data Saver. */
private val QUALITY_PRESETS = listOf(
    QualityPreset.AUTO,
    QualityPreset.QUALITY,
    QualityPreset.BALANCED,
    QualityPreset.LOW_BANDWIDTH,
)

internal fun QualityPreset.displayLabel(): String = when (this) {
    QualityPreset.AUTO -> "Auto"
    QualityPreset.QUALITY -> "Quality"
    QualityPreset.BALANCED -> "Balanced"
    QualityPreset.LOW_BANDWIDTH -> "Data Saver"
}

internal fun AdaptiveQualityLevel.displayLabel(): String = when (this) {
    AdaptiveQualityLevel.EXCELLENT -> "Excellent"
    AdaptiveQualityLevel.GOOD -> "Good"
    AdaptiveQualityLevel.FAIR -> "Fair"
    AdaptiveQualityLevel.POOR -> "Poor"
    AdaptiveQualityLevel.CRITICAL -> "Critical"
}

/** Severity-progressive container tint: good→primary, fair→tertiary, poor/critical→error. */
@Composable
private fun AdaptiveQualityLevel.containerColor(): Color = when (this) {
    AdaptiveQualityLevel.EXCELLENT, AdaptiveQualityLevel.GOOD -> MaterialTheme.colorScheme.primaryContainer
    AdaptiveQualityLevel.FAIR -> MaterialTheme.colorScheme.tertiaryContainer
    AdaptiveQualityLevel.POOR -> MaterialTheme.colorScheme.errorContainer
    AdaptiveQualityLevel.CRITICAL -> MaterialTheme.colorScheme.error
}

@Composable
private fun AdaptiveQualityLevel.contentColor(): Color = when (this) {
    AdaptiveQualityLevel.EXCELLENT, AdaptiveQualityLevel.GOOD -> MaterialTheme.colorScheme.onPrimaryContainer
    AdaptiveQualityLevel.FAIR -> MaterialTheme.colorScheme.onTertiaryContainer
    AdaptiveQualityLevel.POOR -> MaterialTheme.colorScheme.onErrorContainer
    AdaptiveQualityLevel.CRITICAL -> MaterialTheme.colorScheme.onError
}
