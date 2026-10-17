package com.lumina.ui.components.session

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lumina.ui.platform.reducedMotionRequested
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_session_tools
import org.jetbrains.compose.resources.stringResource

/**
 * Modal tools share the session's available bounds, rather than the dialog's
 * platform default width. Compose Dialog isolates local keyboard focus
 * and blocks interaction with the mounted remote surface. Content owns its
 * heading, close action and scrolling; Escape dismisses the current tool.
 */
@Composable
internal fun FineControlToolPanel(
    viewportWidth: Dp,
    viewportHeight: Dp,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val l10nSessionTools = stringResource(Res.string.session_session_tools)
    val reduceMotion = reducedMotionRequested()
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val progress by animateFloatAsState(
        targetValue = if (entered || reduceMotion) 1f else 0f,
        animationSpec = tween(if (reduceMotion) 0 else 180, easing = FastOutSlowInEasing),
        label = "Session panel entry",
    )
    val wide = viewportWidth >= 900.dp && viewportHeight >= 480.dp
    val margin = if (wide) 24.dp else 12.dp
    val availableWidth = (viewportWidth - margin * 2).coerceAtLeast(0.dp)
    val availableHeight = (viewportHeight - margin * 2).coerceAtLeast(0.dp)
    val panelWidth = if (wide) minOf(460.dp, availableWidth) else minOf(600.dp, availableWidth)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = modifier.imePadding().width(panelWidth).heightIn(max = availableHeight).graphicsLayer {
                alpha = progress
                translationY = 16.dp.toPx() * (1f - progress)
            }.onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onDismiss()
                    true
                } else {
                    false
                }
            }.semantics { paneTitle = l10nSessionTools },
            shape = RoundedCornerShape(4.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),

            content = content,
        )
    }
}
