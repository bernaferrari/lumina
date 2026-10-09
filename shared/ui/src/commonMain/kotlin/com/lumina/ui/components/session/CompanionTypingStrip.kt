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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.home.OmarchyHomeIcons

private const val KEY_BACKSPACE = 8
private const val KEY_TAB = 9
private const val KEY_ENTER = 13
private const val KEY_ESCAPE = 27
private const val KEY_CTRL = 17
private const val KEY_ALT = 18
private const val KEY_SUPER = 91

/**
 * The text the hidden field always holds, so a backspace on an "empty" field still arrives
 * as a deletion we can forward.
 */
private const val SENTINEL = "\u200B\u200B"

/**
 * Typing on a phone, the way Chrome Remote Desktop does it: the phone's own keyboard, with
 * one strip above it for the keys a phone keyboard lacks. Every character and backspace is
 * sent the moment it's typed. Ctrl, Alt and Super are one-shot: they apply to the next key.
 */
@Composable
internal fun CompanionTypingStrip(
    enabled: Boolean,
    onInput: (List<SunshineInputEvent>) -> Unit,
    onTrackpad: (() -> Unit)?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val send by rememberUpdatedState(onInput)
    var held by remember { mutableStateOf(emptySet<Int>()) }
    var field by remember { mutableStateOf(TextFieldValue(SENTINEL, TextRange(SENTINEL.length))) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }

    fun key(code: Int) {
        send(streamKeyChord(code, held))
        held = emptySet()
    }

    fun typed(text: String) {
        text.forEach { char ->
            when {
                char == '\n' -> key(KEY_ENTER)
                // With a modifier held, a letter or digit is a shortcut (Ctrl+C, Super+1), not text.
                held.isNotEmpty() && (char.isLetterOrDigit() && char.code < 128) -> key(char.uppercaseChar().code)
                else -> send(listOf(SunshineInputEvent.Text(char.toString())))
            }
        }
    }

    Box(modifier.fillMaxWidth()) {
        // Off-screen in all but name: it only exists to bring up and listen to the phone's keyboard.
        BasicTextField(
            value = field,
            onValueChange = { next ->
                if (!enabled) return@BasicTextField
                val text = next.text
                when {
                    text.length < SENTINEL.length -> repeat(SENTINEL.length - text.length) { key(KEY_BACKSPACE) }
                    text.startsWith(SENTINEL) -> typed(text.removePrefix(SENTINEL))
                    else -> typed(text.replace("\u200B", ""))
                }
                field = TextFieldValue(SENTINEL, TextRange(SENTINEL.length))
            },
            modifier = Modifier.size(1.dp).alpha(0f).focusRequester(focus)
                .semantics { contentDescription = "Type on the computer" },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Text,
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
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StripKey("Esc", enabled) { key(KEY_ESCAPE) }
                StripKey("Tab", enabled) { key(KEY_TAB) }
                listOf("Ctrl" to KEY_CTRL, "Alt" to KEY_ALT, "Super" to KEY_SUPER).forEach { (label, code) ->
                    StripKey(label, enabled, latched = code in held) {
                        held = if (code in held) held - code else held + code
                    }
                }
                remoteArrowKeysInOrder.forEach { (label, code) -> StripKey(label, enabled) { key(code) } }
            }
            if (onTrackpad != null) {
                IconButton(onClick = onTrackpad) {
                    Icon(OmarchyHomeIcons.Trackpad, "Trackpad", Modifier.size(20.dp))
                }
            }
            IconButton(onClick = {
                keyboard?.hide()
                onClose()
            }) {
                Icon(OmarchyHomeIcons.ChevronDown, "Hide keyboard", Modifier.size(20.dp))
            }
        }
    }
}

private val remoteArrowKeysInOrder = listOf("←" to 37, "↓" to 40, "↑" to 38, "→" to 39)

@Composable
private fun StripKey(label: String, enabled: Boolean, latched: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .heightIn(min = 36.dp)
            .widthIn(min = 40.dp)
            .background(if (latched) colors.primary else colors.surfaceContainerHighest, RoundedCornerShape(5.dp))
            .semantics { selected = latched }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
            color = if (latched) colors.onPrimary else colors.onSurface,
        )
    }
}
