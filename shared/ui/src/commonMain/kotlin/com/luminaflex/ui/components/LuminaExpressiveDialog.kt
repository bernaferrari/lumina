package com.luminaflex.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.luminaflex.ui.theme.LuminaExpressiveMotion
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Material 3 Expressive dialog — elevated surface with expressive motion. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaExpressiveDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    confirmLabel: String = "OK",
    dismissLabel: String? = "Cancel",
    confirmEnabled: Boolean = true,
    onConfirm: () -> Unit,
    content: @Composable () -> Unit,
) {
    val visibility = remember { MutableTransitionState(false) }
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }

    LaunchedEffect(visible) {
        visibility.targetState = visible
        if (visible) closing = false
    }

    if (!visible && visibility.isIdle && !visibility.currentState) return

    val spatialSpec = LuminaExpressiveMotion.defaultSpatialSpec<Float>()
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()

    fun closeThen(action: () -> Unit) {
        if (closing) return
        closing = true
        visibility.targetState = false
        scope.launch {
            // Follow the actual motion duration (including the system's reduced-motion scale).
            androidx.compose.runtime.snapshotFlow { visibility.isIdle && !visibility.currentState }.first { it }
            action()
        }
    }

    Dialog(
        onDismissRequest = { closeThen(onDismiss) },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        AnimatedVisibility(
            visibleState = visibility,
            enter = fadeIn(effectsSpec) + scaleIn(spatialSpec, initialScale = 0.92f),
            exit = fadeOut(effectsSpec) + scaleOut(spatialSpec, targetScale = 0.92f),
        ) {
            Surface(
                modifier = modifier.imePadding().widthIn(max = 480.dp).fillMaxWidth().padding(horizontal = 20.dp),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    content()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (dismissLabel != null) {
                            TextButton(onClick = { closeThen(onDismiss) }) {
                                Text(dismissLabel)
                            }
                        }
                        Button(
                            onClick = { closeThen(onConfirm) },
                            enabled = confirmEnabled,
                        ) {
                            Text(confirmLabel)
                        }
                    }
                }
            }
        }
    }
}
