package com.lumina.ui.components.session

import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.FormFieldHint
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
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
    text.isEmpty() -> emptyList()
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

/** Literal key accessories and an explicit local text composer above the native IME. */
@Composable
internal fun CompanionStreamKeyboard(
    visible: Boolean,
    draft: String,
    onDraftChange: (String) -> Unit,
    onPaste: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
    onInput: (SunshineInputEvent) -> Unit,
    onChord: (List<SunshineInputEvent>) -> Unit = { events -> events.forEach(onInput) },
    targetKey: Any? = null,
) {
    val fineTextRequested = stringResource(Res.string.fine_text_requested)
    val fineRemoteKeyboard = stringResource(Res.string.fine_remote_keyboard)
    val fineKeyboard = stringResource(Res.string.fine_keyboard)
    val fineHideText = stringResource(Res.string.fine_hide_text)
    val fineComposeText = stringResource(Res.string.fine_compose_text)
    val fineTextToSend = stringResource(Res.string.fine_text_to_send)
    val fineTextHint = stringResource(Res.string.fine_text_hint)
    val fineSendText = stringResource(Res.string.fine_send_text)
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var composing by remember(targetKey, visible) { mutableStateOf(false) }
    var feedback by remember(targetKey, visible) { mutableStateOf<String?>(null) }
    fun clearFocus() {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    LaunchedEffect(visible, composing, targetKey) {
        if (visible && composing) {
            if (focus.requestFocus()) keyboard?.show()
        } else {
            clearFocus()
        }
    }
    DisposableEffect(Unit) { onDispose { clearFocus() } }
    if (!visible) return
    fun submit() {
        if (draft.isEmpty()) return
        val input = streamTextSubmission(draft)
        if (input.isEmpty()) return
        if (onPaste != null) onPaste(draft) else onChord(input)
        onDraftChange("")
        feedback = fineTextRequested
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(4.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.semantics { contentDescription = fineRemoteKeyboard },
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(fineKeyboard, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                OmarchyTextButton(onClick = { composing = !composing }) { Text(if (composing) fineHideText else fineComposeText) }
                IconButton(onClick = {
                    clearFocus()
                    onDismiss()
                }) {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Close, stringResource(Res.string.companion_close_keyboard))
                }
            }
            key(targetKey, visible, composing) {
                RemoteKeyAccessory(targetKey, true, onChord)
            }
            if (composing) {
                ConnectionFormField(
                    value = draft,
                    onValueChange = {
                        if (it.encodeToByteArray().size <= 16 * 1024) {
                            onDraftChange(it)
                            feedback = null
                        }
                    },
                    label = fineTextToSend,
                    supportingText = { FormFieldHint(fineTextHint) },
                    modifier = Modifier.padding(horizontal = 8.dp),
                    focusRequester = focus,
                    singleLine = false, maxLines = 3,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit() }),
                )
                OmarchyTextButton(onClick = ::submit, enabled = draft.isNotEmpty(), modifier = Modifier.align(Alignment.End)) {
                    Text(fineSendText)
                }
            }
            feedback?.let {
                Text(
                    it,
                    Modifier.padding(8.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/** Compact adapter keeps the same key and text semantics in other session layouts. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompanionStreamKeyboard(
    visible: Boolean,
    onDismiss: () -> Unit,
    onInput: (SunshineInputEvent) -> Unit,
    onPaste: ((String) -> Unit)? = null,
    onChord: (List<SunshineInputEvent>) -> Unit = { events -> events.forEach(onInput) },
) {
    var draft by remember { mutableStateOf("") }
    if (!visible) return
    ModalBottomSheet(onDismissRequest = onDismiss, dragHandle = null, shape = RoundedCornerShape(4.dp), tonalElevation = 0.dp) {
        Box(Modifier.imePadding()) {
            CompanionStreamKeyboard(true, draft, { draft = it }, onPaste, onDismiss, onInput, onChord)
        }
    }
}
