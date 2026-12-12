package com.lumina.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.stringResource

/**
 * What failed, inside the sheet or step that failed: an error-tinted block in the body, never
 * a card pinned to the window's edge. [title] says what didn't work; [message] says why.
 */
@Composable
fun LuminaErrorCard(
    message: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    retryEnabled: Boolean = true,
) {
    val announcement = stringResource(Res.string.aui_error_card_announcement, title, message)
    val appear = remember { MutableTransitionState(false) }.apply { targetState = true }
    AnimatedVisibility(visibleState = appear, enter = fadeIn(tween(150)), modifier = modifier) {
        Surface(
            Modifier.fillMaxWidth().semantics {
                contentDescription = announcement
                liveRegion = LiveRegionMode.Assertive
            },
            shape = LuminaCorners.Pane,
            color = MaterialTheme.colorScheme.error.copy(alpha = 0.08f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(LuminaIconSize.Medium),
                    )
                    Text(title, style = MaterialTheme.typography.titleMedium)
                }
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                supportingText?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OmarchyTextButton(onClick = onDismiss) { Text(stringResource(Res.string.dismiss)) }
                    OmarchyButton(onClick = onRetry, enabled = retryEnabled) {
                        Icon(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Refresh,
                            contentDescription = null,
                            Modifier.size(LuminaIconSize.Small),
                        )
                        Text(stringResource(Res.string.ux_try_again), modifier = Modifier.padding(start = ButtonDefaults.IconSpacing))
                    }
                }
            }
        }
    }
}
