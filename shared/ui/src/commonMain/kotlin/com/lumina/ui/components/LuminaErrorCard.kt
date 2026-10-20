package com.lumina.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaExpressiveMotion
import org.jetbrains.compose.resources.stringResource

@Composable
fun LuminaErrorCard(
    message: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = stringResource(Res.string.aui_error_no_computers_found),
    supportingText: String? = stringResource(Res.string.aui_error_no_computers_found_help),
    retryEnabled: Boolean = true,
) {
    val announcement = stringResource(Res.string.aui_error_card_announcement, title, message)
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    val spatialSpec = LuminaExpressiveMotion.defaultSpatialSpec<Float>()
    AnimatedVisibility(
        visible = true,
        enter = fadeIn(effectsSpec) + scaleIn(initialScale = 0.96f, animationSpec = spatialSpec),
        exit = fadeOut(effectsSpec),
        modifier = modifier,
    ) {
        LuminaExpressiveSurface(
            modifier =
            Modifier.semantics {
                contentDescription = announcement
                liveRegion = LiveRegionMode.Assertive
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = com.lumina.ui.components.home.OmarchyHomeIcons.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                supportingText?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OmarchyTextButton(onClick = onDismiss, shape = RoundedCornerShape(4.dp)) {
                        Text(stringResource(Res.string.ui_dismiss_48845b))
                    }
                    OmarchyButton(onClick = onRetry, enabled = retryEnabled, shape = RoundedCornerShape(4.dp)) {
                        Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Refresh, contentDescription = null)
                        Text(stringResource(Res.string.ux_try_again), modifier = Modifier.padding(start = 6.dp))
                    }
                }
            }
        }
    }
}
