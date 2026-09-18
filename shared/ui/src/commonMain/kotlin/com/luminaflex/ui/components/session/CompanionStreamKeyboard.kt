package com.luminaflex.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.KeyboardReturn
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.sunshine.SunshineInputEvent

/** Every key press releases its modifiers, so cancellation cannot leave them held. */
internal fun streamKeyChord(keyCode: Int, modifiers: Set<Int> = emptySet()): List<SunshineInputEvent> = buildList {
    modifiers.forEach { add(SunshineInputEvent.Key(it, true)) }
    add(SunshineInputEvent.Key(keyCode, true))
    add(SunshineInputEvent.Key(keyCode, false))
    modifiers.reversed().forEach { add(SunshineInputEvent.Key(it, false)) }
}

/** Send a draft without executing it; Enter is an explicit, separate action. */
internal fun streamTextSubmission(text: String): List<SunshineInputEvent> =
    if (text.isEmpty()) streamKeyChord(0x0D) else listOf(SunshineInputEvent.Text(text))

/** Inline composer above the IME. The remote remains visible and interactive. */
@Composable
internal fun CompanionStreamKeyboard(
    visible: Boolean,
    draft: String,
    onDraftChange: (String) -> Unit,
    onPaste: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
    onInput: (SunshineInputEvent) -> Unit,
) {
    if (!visible) return
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun submit() {
        if (draft.isNotEmpty() && onPaste != null) onPaste(draft)
        else streamTextSubmission(draft).forEach(onInput)
        onDraftChange("")
    }
    LaunchedEffect(Unit) { focus.requestFocus(); keyboard?.show() }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { focus.requestFocus(); keyboard?.show() }) {
                Icon(Icons.Rounded.Keyboard, "Show phone keyboard")
            }
            TextField(
                value = draft,
                onValueChange = { if (it.encodeToByteArray().size <= 16 * 1024) onDraftChange(it) },
                placeholder = { Text("Type text…", style = MaterialTheme.typography.bodyMedium) },
                modifier = Modifier.weight(1f).focusRequester(focus),
                minLines = 1,
                maxLines = 4,
                textStyle = MaterialTheme.typography.bodyMedium,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                keyboardActions = KeyboardActions(onSend = { submit() }),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    focusedIndicatorColor = MaterialTheme.colorScheme.primary,
                    unfocusedIndicatorColor = MaterialTheme.colorScheme.outlineVariant,
                ),
            )
            if (draft.isEmpty()) IconButton(onClick = { streamKeyChord(0x08).forEach(onInput) }) {
                Icon(Icons.AutoMirrored.Rounded.Backspace, "Backspace on computer", Modifier.size(20.dp))
            }
            IconButton(onClick = { submit() }) {
                Icon(if (draft.isEmpty()) Icons.AutoMirrored.Rounded.KeyboardReturn else if (onPaste != null) Icons.Rounded.ContentPaste else Icons.AutoMirrored.Rounded.Send,
                    if (draft.isEmpty()) "Enter on computer" else if (onPaste != null) "Paste text" else "Send text", tint = MaterialTheme.colorScheme.primary)
            }
            IconButton(onClick = { keyboard?.hide(); onDismiss() }) {
                Icon(Icons.Rounded.Close, "Close keyboard", Modifier.size(20.dp))
            }
        }
    }
}

/** Compact sheet adapter for session layouts that do not host the inline bar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompanionStreamKeyboard(
    visible: Boolean,
    onDismiss: () -> Unit,
    onInput: (SunshineInputEvent) -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    if (!visible) return
    ModalBottomSheet(onDismissRequest = onDismiss, dragHandle = null) {
        Box(Modifier.imePadding()) {
            CompanionStreamKeyboard(true, draft, { draft = it }, onDismiss = onDismiss, onInput = onInput)
        }
    }
}
