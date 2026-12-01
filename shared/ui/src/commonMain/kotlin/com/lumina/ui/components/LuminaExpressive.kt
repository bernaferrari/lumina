package com.lumina.ui.components

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaExpressiveMotion
import org.jetbrains.compose.resources.stringResource

/** A plain theme-colored backdrop, for surfaces like the session where the pixel field would distract. */
@Composable
fun LuminaAmbientBackground(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        content()
    }
}

/** The Omarchy background: the theme color with its pixel field. */
@Composable
fun LuminaOmarchyBackdrop(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    // Flat theme background with the Omarchy pixel field, like omarchy.org.
    val input = androidx.compose.runtime.remember { PixelFieldInput() }
    Box(modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).pixelFieldInput(input)) {
        OmarchyPixelField(Modifier.fillMaxSize(), input)
        content()
    }
}

@Composable
fun LuminaExpressiveSurface(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = LuminaCorners.Pane,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Box(modifier = Modifier.padding(20.dp)) {
            content()
        }
    }
}

@Composable
fun LuminaPathChip(label: String, leadingIcon: ImageVector? = null, modifier: Modifier = Modifier, highlighted: Boolean = false) {
    val containerColor =
        if (highlighted) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
        } else {
            MaterialTheme.colorScheme.surface
        }
    val labelColor =
        if (highlighted) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }

    Surface(
        modifier = modifier,
        shape = LuminaCorners.Control,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        color = containerColor,
        tonalElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            leadingIcon?.let { icon ->
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(LuminaIconSize.Small),
                    tint = labelColor,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = labelColor,
            )
        }
    }
}

@Composable
fun LuminaStatusDot(active: Boolean, modifier: Modifier = Modifier) {
    val color by animateColorAsState(
        targetValue =
        if (active) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.outline
        },
        animationSpec = LuminaExpressiveMotion.fastEffectsSpec(),
        label = "statusDot",
    )
    Box(
        modifier =
        modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(color),
    )
}

@Composable
fun LuminaGlassMetricsPanel(
    latencyMs: Int,
    fps: Int,
    bitrateKbps: Int,
    statusLabel: String,
    statusActive: Boolean,
    detailLines: List<String>,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = LuminaCorners.Pane,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LuminaStatusDot(active = statusActive)
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = stringResource(Res.string.session_ms, latencyMs),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(Res.string.aui_metrics_fps_bitrate, fps, bitrateKbps),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            detailLines.forEach { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
