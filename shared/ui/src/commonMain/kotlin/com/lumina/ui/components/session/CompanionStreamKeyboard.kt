package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.FormFieldHint
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import com.lumina.ui.text.UiText
import com.lumina.ui.text.asString
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.viewmodel.session.SessionTextDeliveryState
import com.lumina.ui.viewmodel.session.SessionTextRoute
import com.lumina.ui.viewmodel.session.SessionTextSubmission
import com.lumina.ui.viewmodel.session.literalTextLimitReason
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
    VideoControllerUnavailable,
    VideoNotStreaming,
}

/**
 * One gate keeps the live keyboard, compact keyboard, and their semantics
 * aligned. Input availability never depends on wanting video (RVW-DD): it is
 * deliverable NOW when the Sunshine stream is live, or when the session's own
 * authenticated connection can carry it — a companion session with the video
 * stopped still types and clicks over that connection. Only a Sunshine-only
 * session needs its stream; that dependency is the [VideoNotStreaming]
 * reason's plain meaning.
 *
 * The gate only ENABLES or DISABLES literal-input UI. It never routes: every
 * batch goes to the session-owned dispatcher, which picks the transport once
 * per batch from live state (a held chord may hand off mid-press and each
 * side still lands whole on one sink).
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
    streamLive && controllerAvailable -> StreamKeyboardGate(enabled = true)
    companionConnectionAvailable -> StreamKeyboardGate(enabled = true)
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
    stringResource(Res.string.common_unavailable, reason)
}

/** Target context for delivery receipts, kept out of the compact keyboard header. */
internal fun streamKeyboardTargetLabel(focusedTitle: String?, focusedApp: String?, host: String?): UiText = when {
    !focusedTitle.isNullOrBlank() -> verbatim(focusedTitle)
    !focusedApp.isNullOrBlank() -> verbatim(focusedApp)
    !host.isNullOrBlank() -> verbatim(host)
    else -> uiText(Res.string.sui_keyboard_target_desktop)
}

internal enum class StreamKeyboardFocusAction { Request, Clear }

/** Local text entry is independent of whether the keyboard panel is visible. */
@Stable
internal class StreamKeyboardPanelState {
    var composing by mutableStateOf(false)
        private set
    fun closeComposer() {
        composing = false
    }
    fun toggleComposer() {
        composing = !composing
    }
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
 *
 * Submissions are reject-first and asynchronous: the session reports the
 * decision through a callback — null once the submission was RESERVED (the
 * composer clears its draft then, and not before) or the refusal reason (the
 * draft SURVIVES and the reason shows inline), so oversized text or a full
 * delivery history can never silently drop what the user typed.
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
    /**
     * Routes composed text through the session's delivery bookkeeping:
     * `(text, onDecided)`. The decision arrives once the session has either
     * reserved the recovery record (onDecided(null) — the draft may clear) or
     * refused (onDecided(reason) — the draft must survive and shows the reason).
     */
    onSubmitText: ((String, (UiText?) -> Unit) -> Unit)? = null,
    /** Retry or "Send again" for one record — the session re-submits with a new operation id; the callback reports a refusal reason. */
    onRetryText: ((String, (UiText?) -> Unit) -> Unit)? = null,
    /**
     * The explicit unbound opt-in for a companion-bound record: send its text
     * to whatever is focused NOW. Retry never takes this path implicitly.
     */
    onSendToCurrentText: ((String, (UiText?) -> Unit) -> Unit)? = null,
    /** Edit pulls one record's text back into the draft and dismisses the record. */
    onEditText: (SessionTextSubmission) -> Unit = {},
    /** Discard removes one record without touching the draft. */
    onDiscardText: (String) -> Unit = {},
    /** Readable target identity for the fixed header (N09) — also the destination named by "Send to the focused window". */
    targetLabel: String? = null,
    panelState: StreamKeyboardPanelState = remember(targetKey, visible) { StreamKeyboardPanelState() },
) {
    val fineRemoteKeyboard = stringResource(Res.string.fine_remote_keyboard)
    val fineKeyboard = stringResource(Res.string.common_keyboard)
    val enter = stringResource(Res.string.session_enter)
    val fineTextToSend = stringResource(Res.string.fine_text_to_send)
    val fineTextHint = stringResource(Res.string.fine_text_hint)
    val fineSendText = stringResource(Res.string.fine_send_text)
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val composing = panelState.composing
    var submitError by remember(targetKey) { mutableStateOf<UiText?>(null) }
    var submitting by remember(targetKey) { mutableStateOf(false) }
    var composerHasFocus by remember { mutableStateOf(false) }
    val liveFocus = remember { FocusRequester() }
    val liveKeys = remember(targetKey, visible) { RemoteKeyAccessoryState() }

    /**
     * The pending submit decision, applied INSIDE the composition (main
     * thread): the session invokes onDecided from its Orbit intent, possibly
     * off the main thread and possibly long after the user typed more — so
     * the callback only records the outcome, and the draft is cleared only
     * when it still holds exactly the text that was submitted.
     */
    var pendingDecision by remember(targetKey) { mutableStateOf<Pair<String, UiText?>?>(null) }
    val currentDraft by rememberUpdatedState(draft)
    val currentOnDraftChange by rememberUpdatedState(onDraftChange)
    LaunchedEffect(pendingDecision) {
        val (submitted, rejection) = pendingDecision ?: return@LaunchedEffect
        submitting = false
        if (rejection == null) {
            // Accepted and reserved. Clear the draft ONLY when it still holds
            // the submitted text: anything typed (or pulled back by Edit)
            // after Send belongs to the user, not to this submission.
            if (currentDraft == submitted) {
                currentOnDraftChange("")
                submitError = null
            }
        } else {
            submitError = rejection
        }
        pendingDecision = null
    }
    fun clearFocus() {
        if (composerHasFocus) focusManager.clearFocus(force = true)
        keyboard?.hide()
    }
    LaunchedEffect(visible, composing, targetKey) {
        if (visible && composing) {
            withFrameNanos { }
            if (focus.requestFocus()) keyboard?.show()
        }
    }
    // Only the local composer owns local focus. Opening/closing shortcuts
    // must not steal focus from the video or release a physical key mid-press.
    DisposableEffect(composing) { onDispose { if (composing) clearFocus() } }
    if (!visible) return
    fun submit() {
        if (draft.isEmpty() || submitting) return
        val submitted = draft
        if (onSubmitText != null) {
            // Asynchronous reject-first: the draft clears ONLY when the session
            // reports the submission was reserved; a refusal keeps the draft
            // (and its reason shows inline). While a decision is pending the
            // composer cannot submit a second copy of the same text.
            submitting = true
            onSubmitText(submitted) { rejection ->
                // From the session's thread: record only; the composition
                // applies it (see [pendingDecision]).
                pendingDecision = submitted to rejection
            }
        } else {
            // No session callback (raw literal chord path): validate the same
            // 16 KiB bound locally so an oversized draft is refused loudly.
            literalTextLimitReason(submitted)?.let { reason ->
                submitError = reason
                return
            }
            onChord(streamTextSubmission(submitted))
            submitError = null
            onDraftChange("")
        }
    }
    // The total panel is bounded by the available height (N09): header and the
    // pending footer stay fixed, the body takes what remains and scrolls on
    // its own, so long content never pushes the header or actions off-screen.
    BoxWithConstraints(Modifier.widthIn(max = 440.dp)) {
        val panelMaxHeight = maxHeight
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = LuminaCorners.Pane,
            border = BorderStroke(Dp.Hairline, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.semantics { contentDescription = fineRemoteKeyboard },
        ) {
            Column(Modifier.fillMaxWidth().heightIn(max = panelMaxHeight)) {
                // Keep live input and Close reachable while the extra keys scroll.
                Row(
                    Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = if (composing) 0.dp else 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (composing) {
                        Row(Modifier.weight(1f).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Keyboard, null, Modifier.size(LuminaIconSize.Small))
                            Spacer(Modifier.width(6.dp))
                            Text(fineKeyboard, style = MaterialTheme.typography.labelMedium)
                        }
                    } else {
                        key(targetKey, visible) {
                            LiveTypingField(
                                enabled = true,
                                held = liveKeys.selection.typingModifiers(),
                                onHeld = { remaining ->
                                    if (remaining.isEmpty()) liveKeys.selection = liveKeys.selection.afterKey()
                                },
                                onInput = onChord,
                                focus = liveFocus,
                                hint = stringResource(Res.string.inline_keyboard_type_here),
                                autoFocus = false,
                                modifier = Modifier.weight(1f).padding(end = 4.dp),
                            )
                        }
                    }
                    if (composing) {
                        OmarchyTextButton(onClick = ::submit, enabled = draft.isNotEmpty() && !submitting) {
                            Text(fineSendText)
                        }
                    } else {
                        RemoteAccessoryKey(enter, enter, true, modifier = Modifier.width(64.dp)) {
                            val selection = liveKeys.selection
                            onChord(selection.chord(0x0D))
                            liveKeys.selection = selection.afterKey()
                            liveFocus.requestFocus()
                        }
                    }
                    IconButton(onClick = {
                        clearFocus()
                        onDismiss()
                    }) {
                        Icon(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Close,
                            stringResource(Res.string.companion_close_keyboard),
                            Modifier.size(LuminaIconSize.Medium),
                        )
                    }
                }
                Column(
                    Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                ) {
                    key(targetKey, visible, composing) {
                        RemoteKeyAccessory(
                            resetKey = targetKey,
                            enabled = true,
                            onChord = { events ->
                                onChord(events)
                                if (!composing) liveFocus.requestFocus()
                            },
                            state = liveKeys,
                            onTypingFocus = { if (!composing) liveFocus.requestFocus() },
                            onToggleDraft = panelState::toggleComposer,
                            drafting = composing,
                        )
                    }
                    if (composing) {
                        ConnectionFormField(
                            value = draft,
                            onValueChange = {
                                if (it.encodeToByteArray().size <= 16 * 1024) {
                                    submitError = null
                                    onDraftChange(it)
                                }
                            },
                            label = fineTextToSend,
                            supportingText = { FormFieldHint(fineTextHint) },
                            modifier = Modifier.padding(horizontal = 8.dp),
                            fieldModifier = Modifier.onFocusChanged { composerHasFocus = it.hasFocus },
                            focusRequester = focus,
                            singleLine = false, maxLines = 3,
                            keyboardOptions = liveTypingKeyboardOptions.copy(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { submit() }),
                        )
                        submitError?.let { error ->
                            Text(
                                error.asString(),
                                Modifier.padding(horizontal = 8.dp).fillMaxWidth(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
                // The compact receipt line stays put too: an unconfirmed
                // submission and its actions stay reachable however long the
                // keyboard body scrolls.
                PendingTextRecords(pending, targetLabel, onRetryText, onSendToCurrentText, onEditText, onDiscardText)
            }
        }
    }
}

/**
 * ONE compact receipt line for the LATEST submission — status (sending, sent,
 * delivered, failed) plus the target — with the full history collapsed behind
 * a bounded "Activity" list that opens even when the latest is the ONLY
 * record, and that includes the newest record too. A failed latest shows its
 * reason and actions inline; every other state stays quiet (never
 * failure-red) because unacknowledged delivery is not an error. A sent-quiet
 * record offers an explicit "Send again" with a duplicate-delivery hint,
 * never a Retry.
 */
@Composable
private fun PendingTextRecords(
    pending: List<SessionTextSubmission>,
    targetLabel: String?,
    onRetryText: ((String, (UiText?) -> Unit) -> Unit)?,
    onSendToCurrentText: ((String, (UiText?) -> Unit) -> Unit)?,
    onEditText: (SessionTextSubmission) -> Unit,
    onDiscardText: (String) -> Unit,
) {
    if (pending.isEmpty()) return
    val latest = pending.last()
    var activityOpen by rememberSaveable(latest.opId) { mutableStateOf(false) }
    var latestRefusal by remember(latest.opId) { mutableStateOf<UiText?>(null) }
    val fineTextPending = stringResource(Res.string.fine_text_pending)
    val fineTextSending = stringResource(Res.string.msg_sending_2)
    val fineTextDelivered = stringResource(Res.string.fine_text_delivered)
    val fineTextFailed = stringResource(Res.string.fine_text_failed)
    val fineRetrySend = stringResource(Res.string.platform_retry)
    val fineEditPending = stringResource(Res.string.edit)
    val fineTextActivity = stringResource(Res.string.fine_text_activity)
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp)) {
        val failed = latest.state is SessionTextDeliveryState.Failed
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                buildString {
                    append(
                        when (latest.state) {
                            SessionTextDeliveryState.Sending -> fineTextSending
                            SessionTextDeliveryState.SentUnacknowledged -> fineTextPending
                            SessionTextDeliveryState.Delivered -> fineTextDelivered
                            is SessionTextDeliveryState.Failed -> fineTextFailed
                        },
                    )
                    targetLabel?.let {
                        append(" · ")
                        append(it)
                    }
                },
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (failed && onRetryText != null) {
                OmarchyTextButton(onClick = { onRetryText(latest.opId) { latestRefusal = it } }) { Text(fineRetrySend) }
                OmarchyTextButton(onClick = { onEditText(latest) }) { Text(fineEditPending) }
            }
        }
        if (failed) {
            Text(
                latest.state.reason.asString(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                latest.text,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        latestRefusal?.let { refusal ->
            Text(
                refusal.asString(),
                Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        // Details stay reachable with a single record too; the bounded,
        // scrollable list includes the NEWEST record — every record's actions
        // live here behind its overflow affordance.
        OmarchyTextButton(onClick = { activityOpen = !activityOpen }) {
            Text(
                stringResource(
                    if (activityOpen) Res.string.sui_text_activity_open else Res.string.sui_text_activity_closed,
                    fineTextActivity,
                    pending.size,
                ),
            )
        }
        AnimatedVisibility(activityOpen) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()),
            ) {
                pending.forEach { submission ->
                    key(submission.opId) {
                        ActivityRecord(submission, targetLabel, onRetryText, onSendToCurrentText, onEditText, onDiscardText)
                    }
                }
            }
        }
    }
}

/**
 * One record inside the bounded activity list: status plus ONE readable text
 * line, with per-record actions behind an overflow affordance (•••) that
 * expands full-width action rows on request — the content never competes with
 * four inline buttons. A refused action reports its reason inline under the
 * row; a failed record shows its reason.
 */
@Composable
private fun ActivityRecord(
    submission: SessionTextSubmission,
    targetLabel: String?,
    onRetryText: ((String, (UiText?) -> Unit) -> Unit)?,
    onSendToCurrentText: ((String, (UiText?) -> Unit) -> Unit)?,
    onEditText: (SessionTextSubmission) -> Unit,
    onDiscardText: (String) -> Unit,
) {
    val fineTextPending = stringResource(Res.string.fine_text_pending)
    val fineTextSending = stringResource(Res.string.msg_sending_2)
    val fineTextDelivered = stringResource(Res.string.fine_text_delivered)
    val fineTextFailed = stringResource(Res.string.fine_text_failed)
    val fineRetrySend = stringResource(Res.string.platform_retry)
    val fineSendAgain = stringResource(Res.string.fine_send_again)
    val fineSendAgainHint = stringResource(Res.string.fine_send_again_hint)
    val fineSendToCurrent = stringResource(Res.string.fine_send_to_current)
    val fineEditPending = stringResource(Res.string.edit)
    val fineTextCopy = stringResource(Res.string.fine_text_copy)
    val fineTextDiscard = stringResource(Res.string.protocol_discard)
    val fineMoreActions = stringResource(Res.string.fine_text_more_actions)
    var actionsOpen by rememberSaveable(submission.opId) { mutableStateOf(false) }
    var refusal by remember(submission.opId) { mutableStateOf<UiText?>(null) }
    fun report(rejection: UiText?) {
        refusal = rejection
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    when (submission.state) {
                        SessionTextDeliveryState.Sending -> fineTextSending
                        SessionTextDeliveryState.SentUnacknowledged -> fineTextPending
                        SessionTextDeliveryState.Delivered -> fineTextDelivered
                        is SessionTextDeliveryState.Failed -> fineTextFailed
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (submission.state is SessionTextDeliveryState.Failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    submission.text,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (submission.state is SessionTextDeliveryState.SentUnacknowledged) {
                    Text(
                        fineSendAgainHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                (submission.state as? SessionTextDeliveryState.Failed)?.reason?.let { reason ->
                    Text(
                        reason.asString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(onClick = { actionsOpen = !actionsOpen }) {
                Icon(com.lumina.ui.components.home.OmarchyHomeIcons.More, fineMoreActions)
            }
        }
        refusal?.let { rejected ->
            Text(
                rejected.asString(),
                Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        AnimatedVisibility(actionsOpen) {
            Column(Modifier.fillMaxWidth()) {
                OmarchyTextButton(
                    onClick = { com.lumina.ui.platform.writeClipboardText(submission.text) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(fineTextCopy) }
                if (onRetryText != null) {
                    OmarchyTextButton(
                        onClick = { onRetryText(submission.opId) { report(it) } },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            when (submission.state) {
                                is SessionTextDeliveryState.Failed -> fineRetrySend
                                else -> fineSendAgain
                            },
                        )
                    }
                }
                // Only a companion-target-bound record has a destination
                // guarantee to trade away — the action names where the text
                // would go NOW.
                if (onSendToCurrentText != null &&
                    submission.route == SessionTextRoute.COMPANION &&
                    submission.expectedTarget != null
                ) {
                    OmarchyTextButton(
                        onClick = { onSendToCurrentText(submission.opId) { report(it) } },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(targetLabel?.let { stringResource(Res.string.sui_value_pair, fineSendToCurrent, it) } ?: fineSendToCurrent)
                    }
                }
                OmarchyTextButton(
                    onClick = { onEditText(submission) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(fineEditPending) }
                OmarchyTextButton(
                    onClick = { onDiscardText(submission.opId) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(fineTextDiscard) }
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
    onPaste: ((String, (UiText?) -> Unit) -> Unit)? = null,
    onChord: (List<SunshineInputEvent>) -> Unit = { events -> events.forEach(onInput) },
) {
    var draft by remember { mutableStateOf("") }
    if (!visible) return
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        dragHandle = { com.lumina.ui.components.LuminaSheetDragHandle() },
        shape = com.lumina.ui.components.luminaSheetShape(),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp,
    ) {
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
