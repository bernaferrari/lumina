package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * Modal tools share the session's available bounds, rather than the dialog's
 * platform default width. Dialog owns the scrim, focus isolation and dismissal;
 * the remote surface stays mounted behind it and cannot receive backdrop taps.
 * Content owns its heading, close action and scrolling.
 */
@Composable
internal fun FineControlToolPanel(
    viewportWidth: Dp,
    viewportHeight: Dp,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val wide = viewportWidth >= 900.dp && viewportHeight >= 480.dp
    val margin = if (wide) 24.dp else 12.dp
    val availableWidth = (viewportWidth - margin * 2).coerceAtLeast(0.dp)
    val availableHeight = (viewportHeight - margin * 2).coerceAtLeast(0.dp)
    val panelWidth = if (wide) minOf(460.dp, availableWidth) else minOf(600.dp, availableWidth)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            modifier = modifier.imePadding().width(panelWidth).heightIn(max = availableHeight).onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onDismiss()
                    true
                } else {
                    false
                }
            }.semantics { paneTitle = "Session tools" },
            shape = RoundedCornerShape(4.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),

            content = content,
        )
    }
}
