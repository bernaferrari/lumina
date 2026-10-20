@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.lumina.engine.quality.AdaptiveQualityLevel
import com.lumina.engine.quality.QualityPreset
import com.lumina.ui.components.LuminaChip
import com.lumina.ui.res.Res
import com.lumina.ui.res.sui_quality_level_critical
import com.lumina.ui.res.sui_quality_level_excellent
import com.lumina.ui.res.sui_quality_level_fair
import com.lumina.ui.res.sui_quality_level_good
import com.lumina.ui.res.sui_quality_level_poor
import com.lumina.ui.res.sui_quality_preset_auto
import com.lumina.ui.res.sui_quality_preset_balanced
import com.lumina.ui.res.sui_quality_preset_data_saver
import com.lumina.ui.res.sui_quality_preset_quality
import com.lumina.ui.theme.LuminaExpressiveMotion
import org.jetbrains.compose.resources.stringResource

/**
 * Quality preset selector for the session. Mirrors [com.lumina.ui.components.LuminaViewportPresetBar]:
 * a floating glass surface with [FilterChip]s. In Auto mode a small badge shows the
 * live adaptive level (Excellent…Critical) so users see the stream react to bad Wi-Fi.
 *
 * Wired to [com.lumina.ui.viewmodel.SessionViewModel.adaptiveQualityLevel] /
 * [com.lumina.ui.viewmodel.SessionViewModel.qualityPreset].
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
            shape = RoundedCornerShape(3.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),

            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        ) {
            Row(
                modifier =
                Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                QUALITY_PRESETS.forEach { option ->
                    LuminaChip(selected = preset == option, onClick = { onPresetSelected(option) }, label = option.displayLabel())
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
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SignalStrengthIcon(
                bars = level.signalBars(),
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = level.displayLabel(),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

/** Lit-bar count (4 = full strength) for the current adaptive quality rung. */
private fun AdaptiveQualityLevel.signalBars(): Int = when (this) {
    AdaptiveQualityLevel.EXCELLENT -> 4
    AdaptiveQualityLevel.GOOD -> 3
    AdaptiveQualityLevel.FAIR -> 2
    AdaptiveQualityLevel.POOR -> 1
    AdaptiveQualityLevel.CRITICAL -> 1
}

/** Wi-Fi-style signal glyph: four rising bars, the first [bars] lit, rest dimmed. */
@Composable
private fun SignalStrengthIcon(bars: Int, modifier: Modifier = Modifier) {
    val active = LocalContentColor.current
    val inactive = active.copy(alpha = 0.3f)
    Canvas(modifier = modifier) {
        val total = 4
        val gap = 1.5f
        val barWidth = (size.width - gap * (total - 1)) / total
        val unit = size.height / total
        for (i in 0 until total) {
            val rank = i + 1
            val barHeight = unit * rank
            drawRect(
                color = if (rank <= bars) active else inactive,
                topLeft = Offset(i * (barWidth + gap), size.height - barHeight),
                size = Size(barWidth, barHeight),
            )
        }
    }
}

/** Display order for the selector: Auto, Quality, Balanced, Data Saver. */
private val QUALITY_PRESETS =
    listOf(
        QualityPreset.AUTO,
        QualityPreset.QUALITY,
        QualityPreset.BALANCED,
        QualityPreset.LOW_BANDWIDTH,
    )

@Composable
internal fun QualityPreset.displayLabel(): String = stringResource(
    when (this) {
        QualityPreset.AUTO -> Res.string.sui_quality_preset_auto
        QualityPreset.QUALITY -> Res.string.sui_quality_preset_quality
        QualityPreset.BALANCED -> Res.string.sui_quality_preset_balanced
        QualityPreset.LOW_BANDWIDTH -> Res.string.sui_quality_preset_data_saver
    },
)

@Composable
internal fun AdaptiveQualityLevel.displayLabel(): String = stringResource(
    when (this) {
        AdaptiveQualityLevel.EXCELLENT -> Res.string.sui_quality_level_excellent
        AdaptiveQualityLevel.GOOD -> Res.string.sui_quality_level_good
        AdaptiveQualityLevel.FAIR -> Res.string.sui_quality_level_fair
        AdaptiveQualityLevel.POOR -> Res.string.sui_quality_level_poor
        AdaptiveQualityLevel.CRITICAL -> Res.string.sui_quality_level_critical
    },
)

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
