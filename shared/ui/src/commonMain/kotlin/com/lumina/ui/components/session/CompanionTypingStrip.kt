package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.stringResource

private const val KEY_BACKSPACE = 8
private const val KEY_TAB = 9
private const val KEY_ENTER = 13
private const val KEY_ESCAPE = 27
private const val KEY_CTRL = 17
private const val KEY_ALT = 18
private const val KEY_SUPER = 91

/**
 * Typing on a phone, the way Chrome Remote Desktop does it: the phone's own keyboard, with
 * one strip above it for the keys a phone keyboard lacks. Committed text and explicit backspaces are
 * forwarded; composing text stays on the phone until the IME commits it. Ctrl, Alt and Super are one-shot: they apply to the next key.
 */
@Composable
internal fun CompanionTypingStrip(
    enabled: Boolean,
    onInput: (List<SunshineInputEvent>) -> Unit,
    onTrackpad: (() -> Unit)?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val l10nEsc = stringResource(Res.string.session_esc)
    val l10nTab = stringResource(Res.string.session_tab)
    val l10nUseThePhoneS = stringResource(Res.string.session_use_the_phone_s_keyboard)
    val l10nUseLuminaSKeyboard = stringResource(Res.string.session_use_lumina_s_keyboard)
    val localizedCompanionPointerTrackpad = stringResource(Res.string.session_trackpad)
    val localizedHideKeyboard = stringResource(Res.string.inline_keyboard_hide)

    val send by rememberUpdatedState(onInput)
    var held by remember { mutableStateOf(emptySet<Int>()) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // Lumina's own keys instead of the phone's keyboard; remembered for the session.
    var luminaKeys by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(luminaKeys, enabled, androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused) {
        held = emptySet()
    }

    fun key(code: Int) {
        send(streamKeyChord(code, held))
        held = emptySet()
        focus.requestFocus()
    }

    fun typed(text: String) {
        val emission = typingCommit(text, held)
        emission.events.chunked(32).forEach(send)
        held = emission.modifiers
    }

    androidx.compose.foundation.layout.Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LiveTypingField(
                enabled = enabled,
                held = held,
                onHeld = { held = it },
                onInput = send,
                focus = focus,
                hint = stringResource(Res.string.inline_keyboard_type_here),
                modifier = Modifier.weight(1f).padding(end = 4.dp),
                showSoftwareKeyboard = !luminaKeys,
            )
            IconButton(onClick = { luminaKeys = !luminaKeys }) {
                Icon(
                    if (luminaKeys) OmarchyHomeIcons.Keyboard else OmarchyHomeIcons.Grid,
                    if (luminaKeys) l10nUseThePhoneS else l10nUseLuminaSKeyboard,
                    Modifier.size(LuminaIconSize.Medium),
                )
            }
            if (onTrackpad != null) {
                IconButton(onClick = onTrackpad) {
                    Icon(OmarchyHomeIcons.Trackpad, localizedCompanionPointerTrackpad, Modifier.size(LuminaIconSize.Medium))
                }
            }
            IconButton(onClick = {
                keyboard?.hide()
                onClose()
            }) {
                Icon(OmarchyHomeIcons.Close, localizedHideKeyboard, Modifier.size(LuminaIconSize.Medium))
            }
        }
        if (!luminaKeys) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                ScrollingShortcutKeys(Modifier.weight(1f)) { keySize ->
                    listOf(
                        Res.string.sui_key_super to KEY_SUPER,
                        Res.string.sui_key_ctrl to KEY_CTRL,
                        Res.string.sui_key_shift to TYPING_SHIFT,
                        Res.string.sui_key_alt to KEY_ALT,
                    ).forEach { (label, code) ->
                        val name = stringResource(label)
                        RemoteAccessoryKey(name, name, enabled, code in held, keySize) {
                            held = if (code in held) held - code else held + code
                            focus.requestFocus()
                        }
                    }
                    RemoteAccessoryKey(l10nEsc, l10nEsc, enabled, modifier = keySize) { key(KEY_ESCAPE) }
                    RemoteAccessoryKey(l10nTab, l10nTab, enabled, modifier = keySize) { key(KEY_TAB) }
                }
                RemoteArrowRow(enabled, { held.isEmpty() }, Modifier.size(48.dp), onKey = ::key)
            }
        }
        if (luminaKeys) {
            LuminaKeys(
                enabled = enabled,
                held = held,
                onHeld = { held = it },
                onType = ::typed,
                onKey = ::key,
            )
        }
    }
}

/**
 * Lumina's own keyboard, in Omarchy's square, monospaced style: letters and digits, Shift,
 * Backspace and Enter, with a laptop-style arrow cluster next to the space bar.
 */
@Composable
private fun LuminaKeys(enabled: Boolean, held: Set<Int>, onHeld: (Set<Int>) -> Unit, onType: (String) -> Unit, onKey: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shift = TYPING_SHIFT in held
    val digits = "1234567890"
    val shifted = "!@#$%^&*()"
    val rows = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    fun letter(char: Char) {
        val text = if (shift) char.uppercaseChar() else char
        onType(text.toString())
    }
    androidx.compose.foundation.layout.Column(
        Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(horizontal = 4.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        KeyRow {
            digits.forEachIndexed { index, char ->
                VirtualKey(if (shift) shifted[index].toString() else char.toString(), enabled) {
                    onType(if (shift) shifted[index].toString() else char.toString())
                }
            }
        }
        KeyRow { rows[0].forEach { char -> VirtualKey(if (shift) char.uppercase() else char.toString(), enabled) { letter(char) } } }
        KeyRow(inset = 0.5f) {
            rows[1].forEach { char -> VirtualKey(if (shift) char.uppercase() else char.toString(), enabled) { letter(char) } }
        }
        KeyRow {
            VirtualKey("⇧", enabled, name = stringResource(Res.string.sui_key_shift), weight = 1.5f, latched = shift) {
                onHeld(if (shift) held - TYPING_SHIFT else held + TYPING_SHIFT)
            }
            rows[2].forEach { char -> VirtualKey(if (shift) char.uppercase() else char.toString(), enabled) { letter(char) } }
            VirtualKey("⌫", enabled, name = stringResource(Res.string.session_backspace), weight = 1.5f) { onKey(KEY_BACKSPACE) }
        }
        KeyRow {
            Row(Modifier.weight(4f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(
                    Res.string.sui_key_ctrl to KEY_CTRL,
                    Res.string.sui_key_super to KEY_SUPER,
                    Res.string.sui_key_alt to KEY_ALT,
                ).forEach { (label, code) ->
                    VirtualKey(stringResource(label), enabled, weight = 1f, latched = code in held, small = true) {
                        onHeld(if (code in held) held - code else held + code)
                    }
                }
                VirtualKey(stringResource(Res.string.session_esc), enabled, small = true) { onKey(KEY_ESCAPE) }
            }
            VirtualKey(",", enabled) { onType(",") }
            VirtualKey("↑", enabled, name = stringResource(Res.string.session_arrow_up)) { onKey(38) }
            VirtualKey(".", enabled) { onType(".") }
        }
        KeyRow {
            Row(Modifier.weight(4f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                VirtualKey(stringResource(Res.string.session_tab), enabled, small = true) { onKey(KEY_TAB) }
                VirtualKey(stringResource(Res.string.sui_key_space), enabled, weight = 2f, small = true) { onType(" ") }
                VirtualKey("↵", enabled, name = stringResource(Res.string.session_enter)) { onKey(KEY_ENTER) }
            }
            VirtualKey("←", enabled, name = stringResource(Res.string.session_arrow_left)) { onKey(37) }
            VirtualKey("↓", enabled, name = stringResource(Res.string.session_arrow_down)) { onKey(40) }
            VirtualKey("→", enabled, name = stringResource(Res.string.session_arrow_right)) { onKey(39) }
        }
    }
}

@Composable
private fun KeyRow(inset: Float = 0f, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (inset > 0f) androidx.compose.foundation.layout.Spacer(Modifier.weight(inset))
        content()
        if (inset > 0f) androidx.compose.foundation.layout.Spacer(Modifier.weight(inset))
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.VirtualKey(
    label: String,
    enabled: Boolean,
    weight: Float = 1f,
    latched: Boolean? = null,
    name: String? = null,
    small: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .weight(weight)
            .height(42.dp)
            .background(if (latched == true) colors.primary else colors.surfaceContainerHighest, LuminaCorners.Pane)
            .semantics {
                if (latched != null) selected = latched
                if (name != null) contentDescription = name
            }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = if (small) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyLarge,
            color = if (latched == true) colors.onPrimary else colors.onSurface,
            maxLines = 1,
        )
    }
}
