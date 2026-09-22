package com.luminaflex.ui.components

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.ViewportPreset
import com.luminaflex.ui.theme.LuminaExpressiveMotion

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaViewportPresetBar(
    presets: List<ViewportPreset>,
    selected: ViewportPreset,
    visible: Boolean,
    onSelect: (String) -> Unit,
    onCycle: () -> Unit,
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
            shape = RoundedCornerShape(4.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier =
                Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                presets.forEach { preset ->
                    val isSelected = preset.id == selected.id
                    FilterChip(
                        selected = isSelected,
                        shape = RoundedCornerShape(2.dp),
                        onClick = { onSelect(preset.id) },
                        label = {
                            Text(
                                text = preset.label,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        },
                        colors =
                        FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                            selectedLabelColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                }
                IconButton(onClick = onCycle) {
                    Icon(
                        imageVector = Icons.Rounded.SwapHoriz,
                        contentDescription = "Cycle viewport",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}
