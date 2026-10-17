package com.lumina.ui.components

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

@Composable
fun LuminaRenameHostDialog(visible: Boolean, currentName: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    val l10nSave = stringResource(Res.string.common_save)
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
        title = stringResource(Res.string.ui_rename_computer_aac9ae),
        confirmLabel = l10nSave,
        confirmEnabled = name.text.isNotBlank() && !submitted,
        onConfirm = ::save,
    ) {
        ConnectionFormField(
            value = name,
            onValueChange = { name = it },
            label = stringResource(Res.string.ui_computer_name_e751a0),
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
