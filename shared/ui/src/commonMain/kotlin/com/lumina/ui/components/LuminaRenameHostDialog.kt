package com.lumina.ui.components

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

@Composable
fun LuminaRenameHostDialog(visible: Boolean, currentName: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    if (!visible) return
    var name by remember(currentName) { mutableStateOf(TextFieldValue(currentName, TextRange(0, currentName.length))) }
    val focus = remember { FocusRequester() }
    var submitted by remember(currentName) { mutableStateOf(false) }
    fun save() {
        val trimmed = name.text.trim()
        if (!submitted && trimmed.isNotEmpty()) {
            submitted = true
            onConfirm(trimmed)
        }
    }
    LuminaExpressiveDialog(
        visible = true,
        onDismiss = onDismiss,
        title = "Rename computer",
        confirmLabel = "Save",
        confirmEnabled = name.text.isNotBlank() && !submitted,
        onConfirm = ::save,
    ) {
        ConnectionFormField(
            value = name,
            onValueChange = { name = it },
            label = "Computer name",
            enabled = !submitted,
            onSubmit = ::save,
            focusRequester = focus,
            fieldModifier = Modifier.onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) {
                    false
                } else {
                    when (event.key) {
                        Key.Enter, Key.NumPadEnter -> {
                            save()
                            true
                        }
                        Key.Escape -> {
                            if (!submitted) onDismiss()
                            true
                        }
                        else -> false
                    }
                }
            },
        )
        LaunchedEffect(currentName) { focus.requestFocus() }
    }
}
