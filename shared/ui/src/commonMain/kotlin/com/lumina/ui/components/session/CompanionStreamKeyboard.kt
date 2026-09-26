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
import com.lumina.ui.viewmodel.session.SessionTextDeliveryState
import com.lumina.ui.viewmodel.session.SessionTextSubmission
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

/**
 * The fixed keyboard header shows the real target being typed into: the focused
 * window's title, then its app, then the computer name — "Desktop" as the last
 * resort. Long names truncate in the header; they never push the controls out.
 */
internal fun streamKeyboardTargetLabel(focusedTitle: String?, focusedApp: String?, host: String?): String = when {
    !focusedTitle.isNullOrBlank() -> focusedTitle
    !focusedApp.isNullOrBlank() -> focusedApp
    !host.isNullOrBlank() -> host
    else -> "Desktop"
}

internal enum class StreamKeyboardFocusAction {
    Request,
    Clear,
}

internal fun streamKeyboardFocusAction(visible: Boolean, textEntryAvailable: Boolean): StreamKeyboardFocusAction =
    if (visible && textEntryAvailable) StreamKeyboardFocusAction.Request else StreamKeyboardFocusAction.Clear

/**
 * Literal key accessories and an explicit local text composer above the native IME.
 *
 * Delivery bookkeeping is session-owned (N03): [pending] carries this target's
 * submitted-but-unproven records, and the buttons act on one record by its
 * operation id — a late acknowledgment for one submission never clears
 * another. The panel survives close/reopen because the records live in the
 * session, not this composable.
 */
@Composable
internal fun CompanionStreamKeyboard(
    visible: Boolean,
    draft: String,
    onDraftChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onInput: (SunshineInputEvent) -> Unit,
    onChord: (List<SunshineInputEvent>) -> Unit = { events -> events.forEach(onInput) },
    targetKey: Any? = null,
    /** This target's session-owned submissions, oldest first. */
    pending: List<SessionTextSubmission> = emptyList(),
    /** Routes composed text through the session's delivery bookkeeping. */
    onSubmitText: ((String) -> Unit)? = null,
    /** Retry or "Send again" for one record — the session re-submits with a new operation id. */
    onRetryText: (String) -> Unit = {},
    /** Edit pulls one record's text back into the draft and dismisses the record. */
    onEditText: (SessionTextSubmission) -> Unit = {},
    /** Readable target identity for the fixed header: window title or computer name (N09). */
    targetLabel: String? = null,
) {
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
        val submitted = draft
        onDraftChange("")
        onSubmitText?.invoke(submitted) ?: onChord(streamTextSubmission(submitted))
    }
    // The total panel is bounded by the available height (N09): header and the
    // pending footer stay fixed, the body takes what remains and scrolls on
    // its own, so long content never pushes the header or actions off-screen.
    BoxWithConstraints {
        val panelMaxHeight = maxHeight
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(4.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.semantics { contentDescription = fineRemoteKeyboard },
        ) {
            Column(Modifier.fillMaxWidth().heightIn(max = panelMaxHeight)) {
                // The header row stays put: the panel's identity and Close never scroll away.
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(fineKeyboard, style = MaterialTheme.typography.titleSmall)
                    targetLabel?.let { label ->
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "· $label",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OmarchyTextButton(onClick = { composing = !composing }) { Text(if (composing) fineHideText else fineComposeText) }
                    IconButton(onClick = {
                        clearFocus()
                        onDismiss()
                    }) {
                        Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Close, stringResource(Res.string.companion_close_keyboard))
                    }
                }
                Column(
                    Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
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
                // The pending records stay put too: an unconfirmed submission and its
                // actions stay reachable however long the keyboard body scrolls.
                PendingTextRecords(pending, onRetryText, onEditText)
            }
        }
    }
}

/**
 * Session-owned submissions for one target. A failed send offers Retry/Edit;
 * a sent-quiet record (no application-level ack on its transport) is NOT a
 * failure — it offers an explicit "Send again" with a duplicate-delivery hint.
 */
@Composable
private fun PendingTextRecords(
    pending: List<SessionTextSubmission>,
    onRetryText: (String) -> Unit,
    onEditText: (SessionTextSubmission) -> Unit,
) {
    if (pending.isEmpty()) return
    val fineTextPending = stringResource(Res.string.fine_text_pending)
    val fineTextFailed = stringResource(Res.string.fine_text_failed)
    val fineRetrySend = stringResource(Res.string.fine_retry_send)
    val fineSendAgain = stringResource(Res.string.fine_send_again)
    val fineSendAgainHint = stringResource(Res.string.fine_send_again_hint)
    val fineEditPending = stringResource(Res.string.fine_edit_pending)
    pending.forEach { submission ->
        key(submission.opId) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val state = submission.state
                        Text(
                            when (state) {
                                is SessionTextDeliveryState.Failed -> fineTextFailed
                                SessionTextDeliveryState.SentUnacknowledged -> fineTextPending
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (state is SessionTextDeliveryState.Failed) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        (state as? SessionTextDeliveryState.Failed)?.reason?.let { reason ->
                            Text(
                                reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            submission.text,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (state is SessionTextDeliveryState.SentUnacknowledged) {
                            Text(
                                fineSendAgainHint,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    OmarchyTextButton(onClick = { onRetryText(submission.opId) }) {
                        Text(
                            when (submission.state) {
                                is SessionTextDeliveryState.Failed -> fineRetrySend
                                SessionTextDeliveryState.SentUnacknowledged -> fineSendAgain
                            },
                        )
                    }
                    OmarchyTextButton(onClick = { onEditText(submission) }) { Text(fineEditPending) }
                }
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
            CompanionStreamKeyboard(
                visible = true,
                draft = draft,
                onDraftChange = { draft = it },
                onDismiss = onDismiss,
                onInput = onInput,
                onChord = onChord,
                onSubmitText = onPaste,
            )
        }
    }
}
