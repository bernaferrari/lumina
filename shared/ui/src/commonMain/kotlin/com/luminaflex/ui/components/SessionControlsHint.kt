package com.luminaflex.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.theme.LuminaExpressiveMotion

@Composable
fun SessionControlsHint(hotCornersEnabled: Boolean, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val tip =
        if (hotCornersEnabled) {
            "Tap ≡ for controls. Corners: menu · privacy screen · watch only · leave."
        } else {
            "Tap ≡ at the top for disconnect, privacy screen, files, and more."
        }
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    val spatialSpec = LuminaExpressiveMotion.defaultSpatialSpec<Float>()

    AnimatedVisibility(
        visible = true,
        enter =
        fadeIn(effectsSpec) +
            scaleIn(initialScale = 0.96f, animationSpec = spatialSpec) +
            slideInVertically(initialOffsetY = { -it / 3 }),
        exit = fadeOut(effectsSpec),
        modifier = modifier,
    ) {
        Surface(
            modifier =
            Modifier
                .fillMaxWidth()
                .semantics {
                    contentDescription = tip
                    liveRegion = LiveRegionMode.Polite
                },
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.94f),
            tonalElevation = 2.dp,
            shadowElevation = 2.dp,
        ) {
            Row(
                modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lightbulb,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = tip,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Dismiss tip",
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
        }
    }
}
