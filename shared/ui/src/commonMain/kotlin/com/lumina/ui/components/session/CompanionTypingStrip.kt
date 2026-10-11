package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.platform.sunshineVirtualKeyFor
import com.lumina.ui.res.*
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
    val localizedTypeOnTheComputer = stringResource(Res.string.ui_type_on_the_computer_1ebff1)
    val localizedCompanionPointerTrackpad = stringResource(Res.string.companion_pointer_trackpad)
    val localizedHideKeyboard = stringResource(Res.string.ui_hide_keyboard_a4f903)

    val colors = MaterialTheme.colorScheme
    val send by rememberUpdatedState(onInput)
    var held by remember { mutableStateOf(emptySet<Int>()) }
    var field by remember { mutableStateOf(emptyTypingField()) }
    val focus = remember { FocusRequester() }
    val interceptedKeys = remember { mutableSetOf<Key>() }
    val keyboard = LocalSoftwareKeyboardController.current
    // Lumina's own keys instead of the phone's keyboard; remembered for the session.
    var luminaKeys by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(luminaKeys, enabled) {
        field = emptyTypingField()
        held = emptySet()
        if (luminaKeys) {
            keyboard?.hide()
        } else {
            focus.requestFocus()
            keyboard?.show()
        }
    }

    fun key(code: Int) {
        send(streamKeyChord(code, held))
        held = emptySet()
    }

    fun typed(text: String) {
        val emission = typingCommit(text, held)
        emission.events.chunked(32).forEach(send)
        held = emission.modifiers
    }

    androidx.compose.foundation.layout.Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth()) {
            // Off-screen in all but name: it only exists to bring up and listen to the phone's keyboard.
            BasicTextField(
                value = field,
                onValueChange = { next ->
                    if (!enabled) return@BasicTextField
                    val edit = typingFieldEdit(field, next, held)
                    field = edit.field
                    held = edit.emission.modifiers
                    edit.emission.events.chunked(32).forEach(send)
                },
                modifier = Modifier.size(1.dp).alpha(0f).focusRequester(focus)
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyUp) return@onPreviewKeyEvent interceptedKeys.remove(event.key)
                        if (!enabled || field.composition != null || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        val code = sunshineVirtualKeyFor(event.key)
                        val physicalModifiers = buildSet {
                            if (event.isCtrlPressed) add(KEY_CTRL)
                            if (event.isAltPressed) add(KEY_ALT)
                            if (event.isMetaPressed) add(KEY_SUPER)
                            if (event.isShiftPressed) add(TYPING_SHIFT)
                        }
                        val explicitKey = code in listOf(KEY_BACKSPACE, KEY_TAB, KEY_ENTER, KEY_ESCAPE, 37, 38, 39, 40, 46, 36, 35, 33, 34)
                        if (code == 0 ||
                            code in listOf(0xA0, 0xA2, 0xA4, KEY_SUPER) ||
                            (!explicitKey && ((physicalModifiers + held) - TYPING_SHIFT).isEmpty())
                        ) {
                            return@onPreviewKeyEvent false
                        }
                        send(streamKeyChord(code, physicalModifiers + held))
                        held = emptySet()
                        interceptedKeys.add(event.key)
                        true
                    }
                    .semantics { contentDescription = localizedTypeOnTheComputer },
                // A password field, as Chrome Remote Desktop does: keyboards then drop their
                // suggestion and toolbar rows and stop autocorrecting what goes to the computer.
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.None,
                    autoCorrectEnabled = false,
                ),
            )
            Row(
                Modifier.fillMaxWidth().height(48.dp).background(colors.surfaceContainerHigh)
                    .border(width = 0.5.dp, color = colors.outlineVariant)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val scroll = rememberScrollState()
                Row(
                    Modifier.weight(1f)
                        // A soft fade at the end says there's more to scroll to.
                        .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            if (scroll.value < scroll.maxValue) {
                                drawRect(
                                    androidx.compose.ui.graphics.Brush.horizontalGradient(
                                        0f to androidx.compose.ui.graphics.Color.Black,
                                        1f to androidx.compose.ui.graphics.Color.Transparent,
                                        startX = size.width - 28.dp.toPx(),
                                        endX = size.width,
                                    ),
                                    blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                                )
                            }
                        }
                        .horizontalScroll(scroll),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StripKey("Esc", enabled) { key(KEY_ESCAPE) }
                    StripKey("Tab", enabled) { key(KEY_TAB) }
                    // Lumina's keyboard has Ctrl, Super and Alt on its bottom row; the phone's doesn't.
                    if (!luminaKeys) {
                        listOf(
                            "Ctrl" to KEY_CTRL,
                            "Shift" to TYPING_SHIFT,
                            "Alt" to KEY_ALT,
                            "Super" to KEY_SUPER,
                        ).forEach { (label, code) ->
                            StripKey(label, enabled, latched = code in held) {
                                held = if (code in held) held - code else held + code
                            }
                        }
                    }
                    remoteArrowKeysInOrder.forEach { (label, code) -> StripKey(label, enabled) { key(code) } }
                }
                IconButton(onClick = { luminaKeys = !luminaKeys }) {
                    Icon(
                        if (luminaKeys) OmarchyHomeIcons.Keyboard else OmarchyHomeIcons.Grid,
                        if (luminaKeys) "Use the phone’s keyboard" else "Use Lumina’s keyboard",
                        Modifier.size(20.dp),
                    )
                }
                if (onTrackpad != null) {
                    IconButton(onClick = onTrackpad) {
                        Icon(OmarchyHomeIcons.Trackpad, localizedCompanionPointerTrackpad, Modifier.size(20.dp))
                    }
                }
                IconButton(onClick = {
                    keyboard?.hide()
                    onClose()
                }) {
                    Icon(OmarchyHomeIcons.ChevronDown, localizedHideKeyboard, Modifier.size(20.dp))
                }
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
 * Backspace and Enter, and Ctrl, Super and Alt beside the space bar. The strip above keeps
 * Esc, Tab and the arrows. Shift is one-shot, like the modifiers.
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
        verticalArrangement = Arrangement.spacedBy(6.dp),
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
            VirtualKey("⇧", enabled, weight = 1.5f, latched = shift) { onHeld(if (shift) held - TYPING_SHIFT else held + TYPING_SHIFT) }
            rows[2].forEach { char -> VirtualKey(if (shift) char.uppercase() else char.toString(), enabled) { letter(char) } }
            VirtualKey("⌫", enabled, weight = 1.5f) { onKey(KEY_BACKSPACE) }
        }
        KeyRow {
            listOf("Ctrl" to KEY_CTRL, "Super" to KEY_SUPER, "Alt" to KEY_ALT).forEach { (label, code) ->
                VirtualKey(label, enabled, weight = 1.3f, latched = code in held, small = true) {
                    onHeld(if (code in held) held - code else held + code)
                }
            }
            VirtualKey(" ", enabled, weight = 4f) { onType(" ") }
            VirtualKey(",", enabled) { onType(",") }
            VirtualKey(".", enabled) { onType(".") }
            VirtualKey("↵", enabled, weight = 1.5f) { onKey(KEY_ENTER) }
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
    latched: Boolean = false,
    small: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .weight(weight)
            .height(42.dp)
            .background(if (latched) colors.primary else colors.surfaceContainerHighest, RoundedCornerShape(4.dp))
            .semantics { selected = latched }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(
                fontSize = if (small) 12.sp else 16.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            ),
            color = if (latched) colors.onPrimary else colors.onSurface,
            maxLines = 1,
        )
    }
}

private val remoteArrowKeysInOrder = listOf("←" to 37, "↓" to 40, "↑" to 38, "→" to 39)

@Composable
private fun StripKey(label: String, enabled: Boolean, latched: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .heightIn(min = 36.dp)
            .widthIn(min = 36.dp)
            .background(if (latched) colors.primary else colors.surfaceContainerHighest, RoundedCornerShape(5.dp))
            .semantics { selected = latched }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = if (latched) colors.onPrimary else colors.onSurface,
        )
    }
}
