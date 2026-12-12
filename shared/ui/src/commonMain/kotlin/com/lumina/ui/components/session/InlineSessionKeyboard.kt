package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.BackspaceCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.EditProcessor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.MoveCursorCommand
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.components.resolveVncKeySym
import com.lumina.ui.components.settings.ConnectedChoiceRow
import com.lumina.ui.res.Res
import com.lumina.ui.res.inline_keyboard_draft_hint
import com.lumina.ui.res.inline_keyboard_hide
import com.lumina.ui.res.inline_keyboard_type_here
import com.lumina.ui.res.inline_mode_draft
import com.lumina.ui.res.inline_mode_live
import com.lumina.ui.res.inline_typing_mode
import com.lumina.ui.res.send
import com.lumina.ui.res.session_arrow_down
import com.lumina.ui.res.session_arrow_left
import com.lumina.ui.res.session_arrow_right
import com.lumina.ui.res.session_arrow_up
import com.lumina.ui.res.session_backspace
import com.lumina.ui.res.sui_key_enter
import com.lumina.ui.res.sui_key_esc
import com.lumina.ui.res.sui_key_tab
import com.lumina.ui.text.UiText
import com.lumina.ui.text.asString
import com.lumina.ui.theme.LuminaCorners
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

internal enum class InlineTypingMode { Live, Draft }

/** Focus, draft, and one-shot modifier state shared by the dock field, strip, and chrome layout. */
@Stable
internal class InlineSessionKeyboardState {
    val focus = FocusRequester()
    val accessory = RemoteKeyAccessoryState()
    var focused by mutableStateOf(false)
    var mode by mutableStateOf(InlineTypingMode.Live)
    var draft by mutableStateOf(TextFieldValue())
    var sending by mutableStateOf(false)
    var error by mutableStateOf<UiText?>(null)

    fun editDraft(command: EditCommand) {
        val editor = EditProcessor()
        editor.reset(draft, null)
        draft = editor.apply(listOf(command))
        error = null
    }

    fun chooseMode(next: InlineTypingMode) {
        if (mode == next || sending) return
        accessory.selection = accessory.selection.copy(modifiers = emptySet())
        mode = next
        error = null
    }
}

@Composable
internal fun rememberInlineSessionKeyboardState(resetKey: Any?): InlineSessionKeyboardState = remember(resetKey) {
    InlineSessionKeyboardState()
}

/** VNC carries X11 keysyms; Sunshine-style Windows virtual-key letters need their Latin keysyms. */
internal fun inlineVncKeySym(keyCode: Int): Int = when (keyCode) {
    in 65..90 -> keyCode + 32
    186 -> 0x3B
    187 -> 0x3D
    188 -> 0x2C
    189 -> 0x2D
    190 -> 0x2E
    191 -> 0x2F
    192 -> 0x60
    219 -> 0x5B
    220 -> 0x5C
    221 -> 0x5D
    222 -> 0x27
    else -> resolveVncKeySym(keyCode)
}

internal fun inlineKeyboardBatch(events: List<SunshineInputEvent>, vncSession: Boolean): List<SunshineInputEvent> = if (!vncSession) {
    events
} else {
    events.map { event ->
        when (event) {
            is SunshineInputEvent.Key -> event.copy(keyCode = inlineVncKeySym(event.keyCode))
            else -> event
        }
    }
}

/** One compact accessory row spanning the dock, directly above the software keyboard. */
@Composable
internal fun InlineSessionKeyboardAccessory(
    state: InlineSessionKeyboardState,
    enabled: Boolean,
    active: Boolean,
    onInput: (List<SunshineInputEvent>) -> Unit,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selection by state.accessory::selection
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(active, enabled, windowFocused) {
        if (!active || !enabled || !windowFocused) selection = selection.copy(modifiers = emptySet())
    }
    fun send(code: Int) {
        if (!enabled) return
        onInput(streamKeyChord(code, selection.typingModifiers()))
        selection = selection.afterKey()
    }
    Row(
        modifier.fillMaxWidth().padding(start = 4.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.mode == InlineTypingMode.Draft) {
                RemoteAccessoryKey("←", stringResource(Res.string.session_arrow_left), enabled) {
                    state.editDraft(MoveCursorCommand(-1))
                }
                RemoteAccessoryKey("→", stringResource(Res.string.session_arrow_right), enabled) {
                    state.editDraft(MoveCursorCommand(1))
                }
            } else {
                RemoteModifier.entries.forEach { key ->
                    val label = stringResource(key.label)
                    RemoteAccessoryKey(label, label, enabled, key in selection.modifiers) {
                        selection = selection.toggle(key)
                        state.focus.requestFocus()
                    }
                }
                val esc = stringResource(Res.string.sui_key_esc)
                val tab = stringResource(Res.string.sui_key_tab)
                RemoteAccessoryKey(esc, esc, enabled) { send(27) }
                RemoteAccessoryKey(tab, tab, enabled, repeatable = { selection.modifiers.isEmpty() }) { send(9) }
                listOf("←" to 37, "↑" to 38, "↓" to 40, "→" to 39).forEach { (label, code) ->
                    val name = stringResource(
                        when (code) {
                            37 -> Res.string.session_arrow_left
                            38 -> Res.string.session_arrow_up
                            40 -> Res.string.session_arrow_down
                            else -> Res.string.session_arrow_right
                        },
                    )
                    RemoteAccessoryKey(label, name, enabled, repeatable = { selection.modifiers.isEmpty() }) { send(code) }
                }
                (1..12).forEach { index ->
                    val label = "F$index"
                    RemoteAccessoryKey(label, "Function key $index", enabled) { send(111 + index) }
                }
            }
        }
        IconButton(onClick = onHide, enabled = enabled, modifier = Modifier.size(48.dp)) {
            Icon(
                OmarchyHomeIcons.Keyboard,
                contentDescription = stringResource(Res.string.inline_keyboard_hide),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
internal fun InlineTypingModeChoice(state: InlineSessionKeyboardState, enabled: Boolean, modifier: Modifier = Modifier) {
    val typingMode = stringResource(Res.string.inline_typing_mode)
    ConnectedChoiceRow(
        options = listOf(
            InlineTypingMode.Live to stringResource(Res.string.inline_mode_live),
            InlineTypingMode.Draft to stringResource(Res.string.inline_mode_draft),
        ),
        selected = state.mode,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().semantics { contentDescription = typingMode },
        onSelected = { state.chooseMode(it) },
    )
}

@Composable
internal fun InlineSessionTypingInput(
    state: InlineSessionKeyboardState,
    enabled: Boolean,
    onInput: (List<SunshineInputEvent>) -> Unit,
    onSendDraft: suspend (String) -> UiText?,
    modifier: Modifier = Modifier,
) {
    var selection by state.accessory::selection
    val scope = rememberCoroutineScope()
    val sendLabel = stringResource(Res.string.send)
    val backspaceLabel = stringResource(Res.string.session_backspace)
    val draftHint = stringResource(Res.string.inline_keyboard_draft_hint)

    fun sendDraft() {
        val submitted = state.draft.text
        if (state.sending || submitted.isEmpty() || !enabled) return
        state.sending = true
        state.error = null
        scope.launch {
            try {
                val failure = onSendDraft(submitted)
                if (failure == null) {
                    if (state.draft.text == submitted) {
                        state.draft = TextFieldValue()
                    }
                } else {
                    state.error = failure
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } finally {
                state.sending = false
            }
        }
    }
    fun liveSpecial(code: Int) {
        if (!enabled) return
        onInput(streamKeyChord(code, selection.typingModifiers()))
        selection = selection.afterKey()
    }
    DisposableEffect(state) {
        onDispose {
            state.focused = false
            selection = selection.copy(modifiers = emptySet())
        }
    }
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).padding(vertical = 8.dp)) {
                if (state.mode == InlineTypingMode.Live) {
                    LiveTypingField(
                        enabled = enabled,
                        held = selection.typingModifiers(),
                        onHeld = { modifiers ->
                            selection = RemoteKeySelection(
                                modifiers = RemoteModifier.entries.filter { it.typingCode in modifiers }.toSet(),
                            )
                        },
                        onInput = onInput,
                        focus = state.focus,
                        autoFocus = false,
                        hint = stringResource(Res.string.inline_keyboard_type_here),
                        onFocusChanged = { focused ->
                            state.focused = focused
                            if (!focused) selection = selection.copy(modifiers = emptySet())
                        },
                        heldProvider = { state.accessory.selection.typingModifiers() },
                        modifier = Modifier.fillMaxWidth(),
                        filled = true,
                    )
                } else {
                    BasicTextField(
                        value = state.draft,
                        onValueChange = { next ->
                            state.draft = next
                            state.error = null
                        },
                        enabled = enabled,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            autoCorrectEnabled = true,
                            keyboardType = KeyboardType.Text,
                            imeAction = ImeAction.Send,
                        ),
                        keyboardActions = KeyboardActions(onSend = { sendDraft() }),
                        maxLines = 2,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .focusRequester(state.focus)
                            .onFocusChanged {
                                state.focused = it.isFocused
                                if (!it.isFocused) selection = selection.copy(modifiers = emptySet())
                            }
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh, LuminaCorners.Pane)
                            .padding(horizontal = 12.dp, vertical = 12.dp)
                            .semantics { contentDescription = draftHint },
                        decorationBox = { inner ->
                            Box {
                                if (state.draft.text.isEmpty()) {
                                    Text(
                                        draftHint,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                inner()
                            }
                        },
                    )
                }
            }
            IconButton(onClick = {
                if (state.mode ==
                    InlineTypingMode.Live
                ) {
                    liveSpecial(8)
                } else {
                    state.editDraft(BackspaceCommand())
                }
            }, enabled = enabled, modifier = Modifier.size(48.dp)) {
                Icon(OmarchyHomeIcons.Backspace, contentDescription = backspaceLabel, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(
                onClick = { if (state.mode == InlineTypingMode.Live) liveSpecial(13) else sendDraft() },
                enabled = enabled && (state.mode == InlineTypingMode.Live || (state.draft.text.isNotEmpty() && !state.sending)),
                modifier = Modifier.size(48.dp).semantics { if (state.mode == InlineTypingMode.Draft) contentDescription = sendLabel },
            ) {
                Icon(
                    if (state.mode == InlineTypingMode.Live) OmarchyHomeIcons.ArrowRight else OmarchyHomeIcons.Send,
                    contentDescription = if (state.mode == InlineTypingMode.Live) stringResource(Res.string.sui_key_enter) else null,
                    tint = if (state.mode ==
                        InlineTypingMode.Draft
                    ) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        state.error?.let { error ->
            Text(
                error.asString(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 6.dp),
            )
        }
    }
}

private val RemoteModifier.typingCode: Int
    get() = when (this) {
        RemoteModifier.Ctrl -> 17
        RemoteModifier.Alt -> 18
        RemoteModifier.Super -> 91
        RemoteModifier.Shift -> TYPING_SHIFT
    }
