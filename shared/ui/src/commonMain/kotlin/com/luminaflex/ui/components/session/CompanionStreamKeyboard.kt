package com.luminaflex.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.KeyboardReturn
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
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
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** Every key press releases its modifiers, so cancellation cannot leave them held. */
internal fun streamKeyChord(keyCode: Int, modifiers: Set<Int> = emptySet()): List<SunshineInputEvent> = buildList {
    modifiers.forEach { add(SunshineInputEvent.Key(it, true)) }
    add(SunshineInputEvent.Key(keyCode, true))
    add(SunshineInputEvent.Key(keyCode, false))
    modifiers.reversed().forEach { add(SunshineInputEvent.Key(it, false)) }
}

/** Encode one bounded Unicode submission for the native Sunshine input path. */
internal fun streamTextSubmission(text: String): List<SunshineInputEvent> = when {
    text.isEmpty() -> streamKeyChord(0x0D)
    text.encodeToByteArray().size > 16 * 1024 -> emptyList()
    else -> listOf(SunshineInputEvent.Text(text))
}

internal data class StreamKeyboardGate(
    val enabled: Boolean,
    val unavailableReason: StreamKeyboardUnavailableReason? = null,
    val customUnavailableReason: String? = null,
)

internal enum class StreamKeyboardUnavailableReason {
    DesktopInputDisabled,
    VideoTurnedOff,
    VideoControllerUnavailable,
    VideoNotStreaming,
}

/** One gate keeps the live keyboard, compact keyboard, and their semantics aligned. */
internal fun streamKeyboardGate(
    sessionInputEnabled: Boolean,
    controllerAvailable: Boolean,
    streamLive: Boolean,
    videoWanted: Boolean = true,
    unavailableReason: String? = null,
): StreamKeyboardGate = when {
    !sessionInputEnabled -> StreamKeyboardGate(
        enabled = false,
        unavailableReason = StreamKeyboardUnavailableReason.DesktopInputDisabled,
        customUnavailableReason = unavailableReason,
    )
    !videoWanted -> StreamKeyboardGate(
        enabled = false,
        unavailableReason = StreamKeyboardUnavailableReason.VideoTurnedOff,
        customUnavailableReason = unavailableReason,
    )
    !controllerAvailable -> StreamKeyboardGate(
        enabled = false,
        unavailableReason = StreamKeyboardUnavailableReason.VideoControllerUnavailable,
        customUnavailableReason = unavailableReason,
    )
    !streamLive -> StreamKeyboardGate(
        enabled = false,
        unavailableReason = StreamKeyboardUnavailableReason.VideoNotStreaming,
        customUnavailableReason = unavailableReason,
    )
    else -> StreamKeyboardGate(true)
}

internal fun streamKeyboardVisibility(requestedVisible: Boolean, gate: StreamKeyboardGate): Boolean = requestedVisible && gate.enabled

@Composable
internal fun streamKeyboardStateDescription(gate: StreamKeyboardGate): String = if (gate.enabled) {
    stringResource(Res.string.companion_keyboard_input_available)
} else {
    val reason = gate.customUnavailableReason ?: stringResource(
        when (gate.unavailableReason) {
            StreamKeyboardUnavailableReason.DesktopInputDisabled -> Res.string.companion_desktop_input_disabled
            StreamKeyboardUnavailableReason.VideoTurnedOff -> Res.string.companion_video_turned_off
            StreamKeyboardUnavailableReason.VideoControllerUnavailable -> Res.string.companion_video_controller_unavailable
            StreamKeyboardUnavailableReason.VideoNotStreaming -> Res.string.companion_video_not_streaming
            null -> Res.string.companion_keyboard_input_unavailable
        },
    )
    stringResource(Res.string.companion_keyboard_unavailable_state, reason)
}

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
    // Every Sunshine controller has a bounded native Unicode path. Host
    // semantic paste remains preferred when advertised because it preserves
    // multiline clipboard behavior for native Wayland apps.
    val textEntryAvailable = true
    var focused by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<StreamKeyboardFeedback?>(null) }
    val enterSent = stringResource(Res.string.companion_enter_sent)
    val textInputRequested = stringResource(
        if (onPaste != null) Res.string.companion_text_paste_requested else Res.string.companion_text_input_requested,
    )
    val textInputFocused = stringResource(
        if (onPaste != null) Res.string.companion_text_paste_focused else Res.string.companion_text_input_focused,
    )
    val textInputNotFocused = stringResource(
        if (onPaste != null) {
            Res.string.companion_keyboard_text_paste_not_focused
        } else {
            Res.string.companion_keyboard_text_input_not_focused
        },
    )
    val textInputLabel = stringResource(
        if (onPaste != null) Res.string.companion_text_paste_label else Res.string.companion_text_input_label,
    )
    val textInputPlaceholder = stringResource(
        if (onPaste != null) Res.string.companion_text_paste_placeholder else Res.string.companion_text_input_placeholder,
    )
    val textInputSendDescription = stringResource(
        if (onPaste != null) Res.string.companion_paste_text_cd else Res.string.companion_send_text_cd,
    )
    val backspaceSent = stringResource(Res.string.companion_backspace_sent)
    val remoteKeyboardDescription = stringResource(Res.string.companion_remote_keyboard)
    val keyboardStateDescription = when {
        focused -> textInputFocused
        else -> textInputNotFocused
    }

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
            feedback = StreamKeyboardFeedback(enterSent)
        } else if (onPaste != null) {
            onPaste(draft)
            onDraftChange("")
            feedback = StreamKeyboardFeedback(textInputRequested)
        } else {
            val submitted = streamTextSubmission(draft)
            if (submitted.isEmpty()) return
            submitted.forEach(onInput)
            onDraftChange("")
            feedback = StreamKeyboardFeedback(textInputRequested)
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
            contentDescription = remoteKeyboardDescription
            stateDescription = keyboardStateDescription
        },
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { if (focus.requestFocus()) keyboard?.show() },
                    enabled = textEntryAvailable,
                ) {
                    Icon(Icons.Rounded.Keyboard, stringResource(Res.string.companion_show_phone_keyboard))
                }
                TextField(
                    value = draft,
                    onValueChange = {
                        if (textEntryAvailable &&
                            it.encodeToByteArray().size <= 16 * 1024
                        ) {
                            feedback = null
                            onDraftChange(it)
                        }
                    },
                    enabled = textEntryAvailable,
                    label = { Text(textInputLabel) },
                    placeholder = {
                        Text(
                            textInputPlaceholder,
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
                if (draft.isEmpty()) {
                    IconButton(onClick = {
                        streamKeyChord(0x08).forEach(onInput)
                        feedback = StreamKeyboardFeedback(backspaceSent)
                    }) {
                        Icon(Icons.AutoMirrored.Rounded.Backspace, stringResource(Res.string.companion_backspace_cd), Modifier.size(20.dp))
                    }
                }
                IconButton(onClick = { submit() }) {
                    Icon(
                        when {
                            draft.isEmpty() -> Icons.AutoMirrored.Rounded.KeyboardReturn
                            onPaste != null -> Icons.Rounded.ContentPaste
                            else -> Icons.AutoMirrored.Rounded.Send
                        },
                        if (draft.isEmpty()) stringResource(Res.string.companion_enter_cd) else textInputSendDescription,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                IconButton(onClick = ::dismiss) {
                    Icon(Icons.Rounded.Close, stringResource(Res.string.companion_close_keyboard), Modifier.size(20.dp))
                }
            }
            feedback?.let { message ->
                Text(
                    message.text,
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 6.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (message.isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

private data class StreamKeyboardFeedback(val text: String, val isError: Boolean = false)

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
