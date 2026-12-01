package com.lumina.ui.components

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** A confirmation with standard Cancel / confirm buttons, drawn by [LuminaConfirmationFrame]. */
@Composable
fun LuminaExpressiveDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    confirmLabel: String = stringResource(Res.string.aui_dialog_ok),
    dismissLabel: String? = stringResource(Res.string.cancel),
    confirmEnabled: Boolean = true,
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (!visible) return
    var handled by remember { mutableStateOf(false) }
    fun dismiss() {
        if (!handled) {
            handled = true
            onDismiss()
        }
    }
    fun confirm() {
        if (!handled && confirmEnabled) {
            handled = true
            onConfirm()
        }
    }
    LuminaConfirmationFrame(
        onDismiss = ::dismiss,
        busy = handled,
        modifier = modifier,
        title = { Text(title, maxLines = 2) },
        body = content,
        actions = {
            if (dismissLabel != null) {
                OmarchyTextButton(onClick = ::dismiss, enabled = !handled) { Text(dismissLabel) }
            }
            OmarchyButton(
                onClick = ::confirm,
                enabled = confirmEnabled && !handled,
                // Irreversible actions read as such: an error-colored confirm, never the accent.
                colors = if (destructive) {
                    androidx.compose.material3.ButtonDefaults.buttonColors(
                        containerColor = androidx.compose.material3.MaterialTheme.colorScheme.error,
                        contentColor = androidx.compose.material3.MaterialTheme.colorScheme.onError,
                    )
                } else {
                    androidx.compose.material3.ButtonDefaults.buttonColors()
                },
            ) {
                Text(confirmLabel)
            }
        },
    )
}
