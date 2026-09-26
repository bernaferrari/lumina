package com.lumina.ui.components.session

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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.FormFieldHint
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import kotlinx.coroutines.launch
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

/** One composer target's text: the draft being edited and its last unconfirmed submission. */
internal data class StreamKeyboardDraftState(
    val draft: String = "",
    /** Submitted text the session has not confirmed; kept until delivery is proven or the user acts. */
    val pending: String? = null,
)

/** Submitting moves the text to pending instead of dropping it, so it stays recoverable. */
internal fun streamKeyboardSubmit(state: StreamKeyboardDraftState, text: String): StreamKeyboardDraftState =
    if (text.isEmpty()) state else state.copy(draft = "", pending = text)

/** Only the session's delivery confirmation clears pending text. */
internal fun streamKeyboardDeliveryConfirmed(state: StreamKeyboardDraftState): StreamKeyboardDraftState = state.copy(pending = null)

/** Retrying re-emits the pending text on the user's tap; it stays pending until confirmed. */
internal fun streamKeyboardRetry(state: StreamKeyboardDraftState): Pair<StreamKeyboardDraftState, String>? =
    state.pending?.let { state to it }

/** Editing pulls the pending text back into the draft and clears the pending slot. */
internal fun streamKeyboardEditPending(state: StreamKeyboardDraftState): StreamKeyboardDraftState =
    state.copy(draft = state.pending ?: state.draft, pending = null)

internal data class StreamKeyboardGate(
    val enabled: Boolean,
    /** Which live connection carries the input; null exactly when [enabled] is false. */
    val route: StreamKeyboardRoute? = null,
    val unavailableReason: StreamKeyboardUnavailableReason? = null,
    val customUnavailableReason: String? = null,
)

internal enum class StreamKeyboardUnavailableReason {
    DesktopInputDisabled,
    VideoControllerUnavailable,
    VideoNotStreaming,
}

/** The connections literal input can ride, in preference order. */
internal enum class StreamKeyboardRoute {
    /** Sunshine's own connection while its stream is live. */
    SUNSHINE_STREAM,

    /** The session's authenticated connection: carries input with video fully stopped. */
    SESSION_CONNECTION,
}

/**
 * One gate keeps the live keyboard, compact keyboard, and their semantics
 * aligned. Input availability never depends on wanting video (RVW-DD): it is
 * deliverable NOW when the Sunshine stream is live, or when the session's own
 * authenticated connection can carry it — a companion session with the video
 * stopped still types and clicks over that connection. Only a Sunshine-only
 * session needs its stream; that dependency is the [VideoNotStreaming]
 * reason's plain meaning.
 */
internal fun streamKeyboardGate(
    sessionInputEnabled: Boolean,
    companionConnectionAvailable: Boolean,
    controllerAvailable: Boolean,
    streamLive: Boolean,
    unavailableReason: String? = null,
): StreamKeyboardGate = when {
    !sessionInputEnabled -> StreamKeyboardGate(
        enabled = false,
        unavailableReason = StreamKeyboardUnavailableReason.DesktopInputDisabled,
        customUnavailableReason = unavailableReason,
    )
    streamLive && controllerAvailable -> StreamKeyboardGate(enabled = true, route = StreamKeyboardRoute.SUNSHINE_STREAM)
    companionConnectionAvailable -> StreamKeyboardGate(enabled = true, route = StreamKeyboardRoute.SESSION_CONNECTION)
    controllerAvailable -> StreamKeyboardGate(
        enabled = false,
        unavailableReason = StreamKeyboardUnavailableReason.VideoNotStreaming,
        customUnavailableReason = unavailableReason,
    )
    else -> StreamKeyboardGate(
        enabled = false,
        unavailableReason = StreamKeyboardUnavailableReason.VideoControllerUnavailable,
        customUnavailableReason = unavailableReason,
    )
}

/**
 * The single literal-input dispatcher the remotes call: picks the sink the
 * gate's live route names, so every sender — hardware keys, gestures, the key
 * accessories — follows one decision. The gate is recomputed as the stream and
 * session states change, and each sink re-checks its own liveness per action
 * (the Sunshine session drops non-streaming batches; the session send surfaces
 * its Result).
 */
internal fun literalInputSink(
    gate: StreamKeyboardGate,
    sunshineStream: (List<SunshineInputEvent>) -> Unit,
    sessionConnection: (List<SunshineInputEvent>) -> Unit,
): (List<SunshineInputEvent>) -> Unit = { events ->
    when (gate.route) {
        StreamKeyboardRoute.SUNSHINE_STREAM -> sunshineStream(events)
        StreamKeyboardRoute.SESSION_CONNECTION -> sessionConnection(events)
        null -> Unit
    }
}

internal fun streamKeyboardVisibility(requestedVisible: Boolean, gate: StreamKeyboardGate): Boolean = requestedVisible && gate.enabled

@Composable
internal fun streamKeyboardStateDescription(gate: StreamKeyboardGate): String = if (gate.enabled) {
    stringResource(Res.string.companion_keyboard_input_available)
} else {
    val reason = gate.customUnavailableReason ?: stringResource(
        when (gate.unavailableReason) {
            StreamKeyboardUnavailableReason.DesktopInputDisabled -> Res.string.companion_desktop_input_disabled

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
    /**
     * Delivery ack for submitted text, threaded from the session's send-text path.
     * Returning true confirms delivery and clears the pending draft; false or no callback
     * leaves it pending with Retry/Edit — delivery is never assumed, never auto-resent.
     */
    onDelivered: (suspend (text: String) -> Boolean)? = null,
) {
    val fineTextRequested = stringResource(Res.string.fine_text_requested)
    val fineTextPending = stringResource(Res.string.fine_text_pending)
    val fineRetrySend = stringResource(Res.string.fine_retry_send)
    val fineEditPending = stringResource(Res.string.fine_edit_pending)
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
    val scope = rememberCoroutineScope()
    var composing by remember(targetKey, visible) { mutableStateOf(false) }
    var feedback by remember(targetKey, visible) { mutableStateOf<String?>(null) }
    // Pending text is per target, like the drafts: switching targets never mixes them.
    val pendingByKey = remember { mutableStateMapOf<Any?, String>() }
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
    fun send(text: String) {
        if (onPaste != null) onPaste(text) else onChord(streamTextSubmission(text))
    }
    fun state() = StreamKeyboardDraftState(draft, pendingByKey[targetKey])
    fun apply(newState: StreamKeyboardDraftState) {
        if (newState.draft != draft) onDraftChange(newState.draft)
        if (newState.pending == null) {
            pendingByKey.remove(targetKey)
        } else {
            if (pendingByKey.size >= 8 && targetKey !in pendingByKey) pendingByKey.remove(pendingByKey.keys.first())
            pendingByKey[targetKey] = newState.pending
        }
    }
    fun submit() {
        if (draft.isEmpty()) return
        if (streamTextSubmission(draft).isEmpty()) return
        val submitted = draft
        apply(streamKeyboardSubmit(state(), submitted))
        send(submitted)
        feedback = fineTextRequested
        onDelivered?.let { ack ->
            scope.launch {
                if (ack(submitted)) apply(streamKeyboardDeliveryConfirmed(state()))
            }
        }
    }
    fun retry() {
        val (newState, text) = streamKeyboardRetry(state()) ?: return
        // A retry is always the user's tap; the text stays pending until confirmed.
        apply(newState)
        send(text)
        feedback = fineTextRequested
    }
    fun editPending() {
        apply(streamKeyboardEditPending(state()))
        composing = true
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(4.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.semantics { contentDescription = fineRemoteKeyboard },
    ) {
        Column(Modifier.fillMaxWidth()) {
            // The header row stays put: the panel's identity and Close never scroll away.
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
            Column(
                Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
            ) {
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
            }
            // The footer stays put too, so an unconfirmed submission and its Retry/Edit
            // controls stay reachable however long the keyboard body scrolls.
            pendingByKey[targetKey]?.let { pendingText ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            fineTextPending,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            pendingText,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OmarchyTextButton(onClick = ::retry) { Text(fineRetrySend) }
                    OmarchyTextButton(onClick = ::editPending) { Text(fineEditPending) }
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
    onDelivered: (suspend (text: String) -> Boolean)? = null,
) {
    var draft by remember { mutableStateOf("") }
    if (!visible) return
    ModalBottomSheet(onDismissRequest = onDismiss, dragHandle = null, shape = RoundedCornerShape(4.dp), tonalElevation = 0.dp) {
        Box(Modifier.imePadding()) {
            CompanionStreamKeyboard(
                visible = true,
                draft = draft,
                onDraftChange = { draft = it },
                onPaste = onPaste,
                onDismiss = onDismiss,
                onInput = onInput,
                onChord = onChord,
                onDelivered = onDelivered,
            )
        }
    }
}
