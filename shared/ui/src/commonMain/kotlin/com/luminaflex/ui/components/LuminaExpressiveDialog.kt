package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Shared compact confirmation panel; the retained name keeps existing callers compatible. */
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
                ) {
                    Text(confirmLabel)
                }
            }
        },
    ) {
        content()
    }
}
