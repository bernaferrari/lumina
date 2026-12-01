package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp

/**
 * Every confirmation in the app, slot-based: a title, body copy in the secondary color, and
 * actions at the end of the footer (dismiss first, confirm last). [LuminaExpressiveDialog] is
 * the same frame with the buttons built for you.
 */
@Composable
fun OmarchyAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) = LuminaConfirmationFrame(onDismissRequest, busy = false, title = title, actions = {
    dismissButton?.invoke()
    confirmButton()
}, body = text)

@Composable
internal fun LuminaConfirmationFrame(
    onDismiss: () -> Unit,
    busy: Boolean,
    title: (@Composable () -> Unit)?,
    actions: @Composable () -> Unit,
    body: (@Composable () -> Unit)?,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
) {
    LuminaDialogFrame(
        title = { ProvideTextStyle(modalTitleStyle()) { title?.invoke() } },
        onDismiss = onDismiss,
        busy = busy,
        modifier = modifier,
        maxPanelWidth = ConfirmationPanelWidth,
        footer = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { actions() }
        },
    ) {
        if (body != null) {
            ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) { body() }
            }
        }
    }
}
