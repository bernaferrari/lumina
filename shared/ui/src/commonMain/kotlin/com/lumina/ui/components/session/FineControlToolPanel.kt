package com.lumina.ui.components.session

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lumina.ui.platform.reducedMotionRequested
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_session_tools
import com.lumina.ui.security.LocalAppPrivacyLocked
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
    if (LocalAppPrivacyLocked.current) return
    val l10nSessionTools = stringResource(Res.string.session_session_tools)
    val reduceMotion = reducedMotionRequested()
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val sheet = com.lumina.ui.components.presentsAsSheet(viewportWidth)
    val progress by animateFloatAsState(
        targetValue = if (entered || reduceMotion) 1f else 0f,
        label = "Session panel entry",
        // A sheet travels its own height, so it gets a little longer and a decelerating curve.
        animationSpec = tween(
            if (reduceMotion) {
                0
            } else if (sheet) {
                260
            } else {
                180
            },
            easing = if (sheet) androidx.compose.animation.core.CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f) else FastOutSlowInEasing,
        ),
    )
    val wide = viewportWidth >= 900.dp && viewportHeight >= 480.dp
    val margin = if (wide) 24.dp else 12.dp
    val availableWidth = (viewportWidth - margin * 2).coerceAtLeast(0.dp)
    val availableHeight = (viewportHeight - margin * 2).coerceAtLeast(0.dp)
    val panelWidth = if (wide) minOf(460.dp, availableWidth) else minOf(600.dp, availableWidth)

    val escape = Modifier.onKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
            onDismiss()
            true
        } else {
            false
        }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        if (sheet) {
            // Phones: the platform's bottom sheet, as every other modal there, rising from the
            // thumb's edge. Tapping the picture above it closes it.
            Column(Modifier.fillMaxSize()) {
                Spacer(
                    Modifier.weight(1f).fillMaxWidth().pointerInput(onDismiss) { detectTapGestures { onDismiss() } },
                )
                Surface(
                    modifier = modifier.fillMaxWidth().heightIn(max = (viewportHeight - 24.dp).coerceAtLeast(0.dp)).graphicsLayer {
                        translationY = size.height * (1f - progress)
                    }.then(escape).semantics { paneTitle = l10nSessionTools },
                    shape = com.lumina.ui.components.luminaSheetShape(),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Column(Modifier.imePadding().windowInsetsPadding(WindowInsets.navigationBars)) {
                        com.lumina.ui.components.LuminaSheetDragHandle()
                        Box(Modifier.weight(1f, fill = false)) { content() }
                    }
                }
            }
            return@Dialog
        }
        Surface(
            modifier = modifier.imePadding().width(panelWidth).heightIn(max = availableHeight).graphicsLayer {
                alpha = progress
                translationY = 16.dp.toPx() * (1f - progress)
            }.then(escape).semantics { paneTitle = l10nSessionTools },
            shape = RoundedCornerShape(4.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),

            content = content,
        )
    }
}
