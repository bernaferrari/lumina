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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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

/**
 * The native Sunshine text path is intentionally not exposed by this surface.
 * Text is only delivered through the separately advertised semantic paste action;
 * an empty draft remains the explicit Enter action.
 */
internal fun streamTextSubmission(text: String): List<SunshineInputEvent> =
    if (text.isEmpty()) streamKeyChord(0x0D) else emptyList()

internal data class StreamKeyboardGate(
    val enabled: Boolean,
    val reason: String? = null,
) {
    val stateDescription: String
        get() = if (enabled) "Keyboard input available." else "Unavailable: ${reason ?: "Keyboard input is unavailable."}"
}

/** One gate keeps the live keyboard, compact keyboard, and their semantics aligned. */
internal fun streamKeyboardGate(
    sessionInputEnabled: Boolean,
    controllerAvailable: Boolean,
    streamLive: Boolean,
    videoWanted: Boolean = true,
    unavailableReason: String? = null,
): StreamKeyboardGate = when {
    !sessionInputEnabled -> StreamKeyboardGate(false, unavailableReason ?: "Desktop input is disabled.")
    !videoWanted -> StreamKeyboardGate(false, "Live video is turned off.")
    !controllerAvailable -> StreamKeyboardGate(false, "Live video controller is unavailable.")
    !streamLive -> StreamKeyboardGate(false, "Live video is not streaming.")
    else -> StreamKeyboardGate(true)
}

internal fun streamKeyboardVisibility(requestedVisible: Boolean, gate: StreamKeyboardGate): Boolean =
    requestedVisible && gate.enabled

internal enum class StreamKeyboardFocusAction {
    Request,
    Clear,
}

internal fun streamKeyboardFocusAction(visible: Boolean, textEntryAvailable: Boolean): StreamKeyboardFocusAction =
    if (visible && textEntryAvailable) StreamKeyboardFocusAction.Request else StreamKeyboardFocusAction.Clear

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
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val textEntryAvailable = onPaste != null
    var focused by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }

    fun clearInputFocus() {
        focused = false
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }

    fun dismiss() {
        clearInputFocus()
        onDismiss()
    }

    fun submit() {
        if (draft.isEmpty()) {
            streamKeyChord(0x0D).forEach(onInput)
            feedback = "Enter sent to computer."
        } else if (onPaste != null) {
            onPaste(draft)
            onDraftChange("")
            feedback = "Text paste requested."
        } else {
            // Never fall back to SunshineInputEvent.Text: the native Unicode path
            // is withheld until composition and layout behavior are reliable.
            feedback = "Text paste is unavailable on this connection."
        }
    }

    val focusAction = streamKeyboardFocusAction(visible, textEntryAvailable)
    LaunchedEffect(focusAction) {
        when (focusAction) {
            StreamKeyboardFocusAction.Request -> if (focus.requestFocus()) keyboard?.show()
            StreamKeyboardFocusAction.Clear -> clearInputFocus()
        }
    }
    DisposableEffect(Unit) {
        onDispose { clearInputFocus() }
    }

    if (!visible) return
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.semantics {
            contentDescription = "Remote keyboard"
            stateDescription = when {
                !textEntryAvailable -> "Keyboard controls available. Text paste is unavailable."
                focused -> "Text paste input is focused."
                else -> "Keyboard controls available. Text paste input is not focused."
            }
        },
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { if (focus.requestFocus()) keyboard?.show() },
                    enabled = textEntryAvailable,
                    modifier = Modifier.semantics {
                        if (!textEntryAvailable) stateDescription = "Unavailable: Text paste is unavailable on this connection."
                    },
                ) {
                    Icon(Icons.Rounded.Keyboard, "Show phone keyboard")
                }
                TextField(
                    value = draft,
                    onValueChange = { if (textEntryAvailable && it.encodeToByteArray().size <= 16 * 1024) { feedback = null; onDraftChange(it) } },
                    enabled = textEntryAvailable,
                    label = { Text("Text paste") },
                    placeholder = {
                        Text(
                            if (textEntryAvailable) "Paste text to computer…" else "Text paste unavailable",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    modifier = Modifier.weight(1f).focusRequester(focus).onFocusChanged { state ->
                        focused = state.isFocused
                    },
                    minLines = 1,
                    maxLines = 4,
                    textStyle = MaterialTheme.typography.bodyMedium,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit() }),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        focusedIndicatorColor = MaterialTheme.colorScheme.primary,
                        unfocusedIndicatorColor = MaterialTheme.colorScheme.outlineVariant,
                    ),
                )
                if (draft.isEmpty()) IconButton(onClick = {
                    streamKeyChord(0x08).forEach(onInput)
                    feedback = "Backspace sent to computer."
                }) {
                    Icon(Icons.AutoMirrored.Rounded.Backspace, "Backspace on computer", Modifier.size(20.dp))
                }
                IconButton(onClick = { submit() }) {
                    Icon(
                        if (draft.isEmpty()) Icons.AutoMirrored.Rounded.KeyboardReturn else Icons.Rounded.ContentPaste,
                        if (draft.isEmpty()) "Enter on computer" else "Paste text",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                IconButton(onClick = ::dismiss) {
                    Icon(Icons.Rounded.Close, "Close keyboard", Modifier.size(20.dp))
                }
            }
            feedback?.let { message ->
                Text(
                    message,
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 6.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (message.contains("unavailable", ignoreCase = true)) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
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
    onPaste: ((String) -> Unit)? = null,
) {
    var draft by remember { mutableStateOf("") }
    if (!visible) return
    ModalBottomSheet(onDismissRequest = onDismiss, dragHandle = null) {
        Box(Modifier.imePadding()) {
            CompanionStreamKeyboard(true, draft, { draft = it }, onPaste = onPaste, onDismiss = onDismiss, onInput = onInput)
        }
    }
}
