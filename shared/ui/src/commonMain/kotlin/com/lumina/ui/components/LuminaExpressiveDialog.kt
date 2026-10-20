package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** Shared compact confirmation panel; the retained name keeps existing callers compatible. */
@Composable
fun LuminaExpressiveDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    confirmLabel: String = stringResource(Res.string.aui_dialog_ok),
    dismissLabel: String? = stringResource(Res.string.aui_dialog_cancel),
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
    LuminaConnectionDialog(
        title = title,
        onDismiss = ::dismiss,
        busy = handled,
        modifier = modifier,
        footer = {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)) {
                if (dismissLabel != null) {
                    OmarchyTextButton(
                        onClick = ::dismiss,
                        enabled = !handled,
                        shape = RoundedCornerShape(4.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(dismissLabel)
                    }
                }
                OmarchyButton(
                    onClick = ::confirm,
                    enabled = confirmEnabled && !handled,
                    shape = RoundedCornerShape(4.dp),
                    modifier = Modifier.heightIn(min = 48.dp),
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
            }
        },
    ) {
        content()
    }
}
