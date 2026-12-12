package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.platform.sunshineVirtualKeyFor
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaCorners
import org.jetbrains.compose.resources.stringResource

private const val KEY_BACKSPACE = 8
private const val KEY_TAB = 9
private const val KEY_ENTER = 13
private const val KEY_ESCAPE = 27
private const val KEY_CTRL = 17
private const val KEY_ALT = 18
private const val KEY_SUPER = 91

internal val liveTypingKeyboardOptions = KeyboardOptions(
    capitalization = KeyboardCapitalization.None,
    keyboardType = KeyboardType.Password,
    imeAction = ImeAction.None,
    autoCorrectEnabled = false,
)

/** A visible input capture surface, not a second copy of the remote document. */
@Composable
internal fun LiveTypingField(
    enabled: Boolean,
    held: Set<Int>,
    onHeld: (Set<Int>) -> Unit,
    onInput: (List<SunshineInputEvent>) -> Unit,
    focus: FocusRequester = remember { FocusRequester() },
    modifier: Modifier = Modifier,
    showSoftwareKeyboard: Boolean = true,
    autoFocus: Boolean = true,
    hint: String? = null,
    onFocusChanged: (Boolean) -> Unit = {},
    heldProvider: () -> Set<Int> = { held },
    filled: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val localizedTypeOnTheComputer = stringResource(Res.string.ui_type_on_the_computer_1ebff1)
    var field by remember { mutableStateOf(emptyTypingField()) }
    var focused by remember { mutableStateOf(false) }
    val interceptedKeys = remember { mutableSetOf<Int>() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(enabled, showSoftwareKeyboard, autoFocus) {
        field = emptyTypingField()
        interceptedKeys.clear()
        if (enabled && autoFocus) {
            withFrameNanos { }
            if (focus.requestFocus()) {
                if (showSoftwareKeyboard) keyboard?.show() else keyboard?.hide()
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            interceptedKeys.clear()
            if (focused) keyboard?.hide()
        }
    }
    Box(modifier) {
        BasicTextField(
            value = field,
            onValueChange = { next ->
                if (!enabled) return@BasicTextField
                val edit = typingFieldEdit(field, next, held)
                field = edit.field
                onHeld(edit.emission.modifiers)
                edit.emission.events.chunked(32).forEach(onInput)
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .semantics(mergeDescendants = true) { contentDescription = localizedTypeOnTheComputer }
                .focusRequester(focus)
                .onFocusChanged {
                    focused = it.isFocused
                    onFocusChanged(it.isFocused)
                }
                .then(if (filled) Modifier.background(colors.surfaceContainerHigh, LuminaCorners.Pane) else Modifier)
                .border(1.dp, if (focused && enabled) colors.primary else colors.outlineVariant, LuminaCorners.Pane)
                .padding(horizontal = 12.dp, vertical = 12.dp)
                .onPreviewKeyEvent { event ->
                    val code = sunshineVirtualKeyFor(event.key)
                    if (event.type == KeyEventType.KeyUp) return@onPreviewKeyEvent interceptedKeys.remove(code)
                    // Desktop KEY_TYPED is separate from down/up and usually has no key code.
                    // An intercepted shortcut must not also insert its printable character.
                    if (event.type == KeyEventType.Unknown) {
                        val typed = event.utf16CodePoint.takeIf { it in 1..0xFFFF }?.toChar()
                        val typedKey = when (typed) {
                            '\b' -> KEY_BACKSPACE
                            '\u007F' -> 46
                            '\u001B' -> KEY_ESCAPE
                            null -> null
                            else -> typingShortcutKey(typed)?.first
                        }
                        return@onPreviewKeyEvent enabled &&
                            (
                                typedKey in interceptedKeys || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed
                                )
                    }
                    if (!enabled || field.composition != null || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val printable = event.remoteHardwarePrintable()
                    val currentHeld = heldProvider()
                    if (printable != null &&
                        !event.isCtrlPressed &&
                        !event.isAltPressed &&
                        !event.isMetaPressed &&
                        (currentHeld - TYPING_SHIFT).isEmpty()
                    ) {
                        val emission = typingCommit(printable, currentHeld)
                        emission.events.chunked(32).forEach(onInput)
                        onHeld(emission.modifiers)
                        interceptedKeys.add(code)
                        return@onPreviewKeyEvent true
                    }
                    val physicalModifiers = buildSet {
                        if (event.isCtrlPressed) add(KEY_CTRL)
                        if (event.isAltPressed) add(KEY_ALT)
                        if (event.isMetaPressed) add(KEY_SUPER)
                        if (event.isShiftPressed) add(TYPING_SHIFT)
                    }
                    val explicitKey =
                        code in 0x70..0x7B ||
                            code in listOf(KEY_BACKSPACE, KEY_TAB, KEY_ENTER, KEY_ESCAPE, 37, 38, 39, 40, 45, 46, 36, 35, 33, 34)
                    if (code == 0 ||
                        code in listOf(0xA0, 0xA2, 0xA4, KEY_SUPER) ||
                        (!explicitKey && ((physicalModifiers + held) - TYPING_SHIFT).isEmpty())
                    ) {
                        return@onPreviewKeyEvent false
                    }
                    onInput(streamKeyChord(code, physicalModifiers + currentHeld))
                    onHeld(emptySet())
                    interceptedKeys.add(code)
                    true
                },
            // Request a private, unsuggested IME. The remote application owns the text;
            // this local capture field retains only an unfinished composition.
            enabled = enabled,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(colors.primary),
            visualTransformation = LiveTypingVisualTransformation,
            decorationBox = { inner ->
                Box {
                    if (field.text == TYPING_SENTINEL) {
                        Text(
                            hint ?: stringResource(Res.string.keyboard_live_hint),
                            style = MaterialTheme.typography.bodyLarge,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    inner()
                }
            },
            keyboardOptions = liveTypingKeyboardOptions,
            maxLines = 2,
        )
    }
}

/** Hide the backspace sentinel while leaving composing text and its caret visible. */
private object LiveTypingVisualTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val prefix = if (text.text.startsWith(TYPING_SENTINEL)) TYPING_SENTINEL.length else 0
        val shown = text.subSequence(prefix, text.length)
        return TransformedText(
            shown,
            object : OffsetMapping {
                override fun originalToTransformed(offset: Int) = (offset - prefix).coerceIn(0, shown.length)
                override fun transformedToOriginal(offset: Int) = (offset + prefix).coerceIn(prefix, text.length)
            },
        )
    }
}

/** Hardware key text is platform-specific; software IME commits remain edit-based. */
internal expect fun KeyEvent.remoteHardwarePrintable(): String?
