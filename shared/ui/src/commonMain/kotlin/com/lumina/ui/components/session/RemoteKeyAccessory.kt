package com.lumina.ui.components.session

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal enum class RemoteModifier(val label: StringResource, val code: Int) {
    Ctrl(Res.string.sui_key_ctrl, 0xA2),
    Super(Res.string.sui_key_super, 0x5B),
    Alt(Res.string.sui_key_alt, 0xA4),
    Shift(Res.string.sui_key_shift, 0xA0),
}

/** Selection is local. Modifiers are only held on the host for one balanced key batch. */
internal data class RemoteKeySelection(val modifiers: Set<RemoteModifier> = emptySet(), val sticky: Boolean = false) {
    fun toggle(modifier: RemoteModifier) = copy(
        modifiers = if (modifier in modifiers) modifiers - modifier else modifiers + modifier,
    )
    fun afterKey() = if (sticky) this else copy(modifiers = emptySet())
    fun chord(code: Int) = streamKeyChord(code, RemoteModifier.entries.filter { it in modifiers }.map { it.code }.toSet())
}

@Stable
internal class RemoteKeyAccessoryState {
    var selection by mutableStateOf(RemoteKeySelection())
}

internal fun RemoteKeySelection.typingModifiers(): Set<Int> = modifiers.map {
    when (it) {
        RemoteModifier.Ctrl -> 17
        RemoteModifier.Alt -> 18
        RemoteModifier.Super -> 91
        RemoteModifier.Shift -> TYPING_SHIFT
    }
}.toSet()

/** Literal keys, not compositor navigation. The platform IME still owns text entry. */
@Composable
internal fun RemoteKeyAccessory(
    resetKey: Any?,
    enabled: Boolean,
    onChord: (List<SunshineInputEvent>) -> Unit,
    modifier: Modifier = Modifier,
    state: RemoteKeyAccessoryState = remember(resetKey) { RemoteKeyAccessoryState() },
    onTypingFocus: () -> Unit = {},
) {
    val l10nEsc = stringResource(Res.string.session_esc)
    val l10nEscape = stringResource(Res.string.session_escape)
    val l10nTab = stringResource(Res.string.session_tab)
    val l10nFn = stringResource(Res.string.session_fn)
    val l10nFunctionAndNavigationKeys = stringResource(Res.string.session_function_and_navigation_keys)
    val fineModifierOptions = stringResource(Res.string.fine_modifier_options)
    val fineKeepModifiers = stringResource(Res.string.fine_keep_modifiers)
    val fineModifierHint = stringResource(Res.string.fine_modifier_hint)
    var selection by state::selection
    var functions by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused, enabled) {
        if (!windowFocused || !enabled) selection = selection.copy(modifiers = emptySet())
    }
    fun send(code: Int) {
        if (!enabled) return
        onChord(selection.chord(code))
        selection = selection.afterKey()
    }
    Column(modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Four 48 dp modifiers (198), navigation (204), and an 8 dp group gap.
            // Use the laptop arrangement whenever it actually fits the panel.
            if (maxWidth >= 410.dp) {
                // Laptop geometry: modifiers on the bottom row, inverted-T arrows,
                // and Backspace above Enter. Keycaps keep their own hit area.
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            RemoteAccessoryKey(l10nEsc, l10nEscape, enabled, modifier = Modifier.weight(1f)) { send(0x1B) }
                            RemoteAccessoryKey(l10nTab, l10nTab, enabled, modifier = Modifier.weight(1f), repeatable = {
                                selection.modifiers.isEmpty()
                            }, resetKey = resetKey) { send(0x09) }
                            RemoteAccessoryKey(l10nFn, l10nFunctionAndNavigationKeys, enabled, functions, Modifier.weight(1f)) {
                                functions =
                                    !functions
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            RemoteModifier.entries.forEach { key ->
                                val keyLabel = stringResource(key.label)
                                RemoteAccessoryKey(keyLabel, keyLabel, enabled, key in selection.modifiers, Modifier.weight(1f)) {
                                    selection =
                                        selection.toggle(key)
                                    onTypingFocus()
                                }
                            }
                        }
                    }
                    RemoteNavigationKeys(enabled, resetKey, { selection.modifiers.isEmpty() }, ::send)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        RemoteModifier.entries.forEach { key ->
                            val keyLabel = stringResource(key.label)
                            RemoteAccessoryKey(keyLabel, keyLabel, enabled, key in selection.modifiers) {
                                selection =
                                    selection.toggle(key)
                                onTypingFocus()
                            }
                        }
                        RemoteAccessoryKey(l10nEsc, l10nEscape, enabled) { send(0x1B) }
                        RemoteAccessoryKey(l10nTab, l10nTab, enabled, repeatable = {
                            selection.modifiers.isEmpty()
                        }, resetKey = resetKey) { send(0x09) }
                        RemoteAccessoryKey(l10nFn, l10nFunctionAndNavigationKeys, enabled, functions) { functions = !functions }
                    }
                    // Navigation keeps the same shape on phones and narrow windows.
                    // Only the modifiers wrap above it; arrows never become a flat row.
                    RemoteNavigationKeys(
                        enabled,
                        resetKey,
                        { selection.modifiers.isEmpty() },
                        ::send,
                        Modifier.align(Alignment.End).horizontalScroll(rememberScrollState()),
                    )
                }
            }
        }
        if (functions) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                listOf(
                    Res.string.sui_key_home to 0x24,
                    Res.string.sui_key_end to 0x23,
                    Res.string.sui_key_page_up to 0x21,
                    Res.string.sui_key_page_down to 0x22,
                    Res.string.sui_key_delete to 0x2E,
                ).forEach { (labelRes, code) ->
                    val label = stringResource(labelRes)
                    RemoteAccessoryKey(label, label, enabled) { send(code) }
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                (1..12).forEach { number -> RemoteAccessoryKey("F$number", "F$number", enabled) { send(0x6F + number) } }
            }
            com.lumina.ui.components.settings.SettingsDisclosure(fineModifierOptions, options) { options = !options }
            if (options) {
                com.lumina.ui.components.settings.LuminaSwitchRow(
                    title = fineKeepModifiers,
                    description = fineModifierHint,
                    checked = selection.sticky,
                    onCheckedChange = { selection = selection.copy(sticky = it, modifiers = emptySet()) },
                )
            }
        }
    }
}

@Composable
private fun RemoteNavigationKeys(
    enabled: Boolean,
    resetKey: Any?,
    repeatable: () -> Boolean,
    onKey: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val l10nArrowUp = stringResource(Res.string.session_arrow_up)
    val l10nArrowLeft = stringResource(Res.string.session_arrow_left)
    val l10nArrowDown = stringResource(Res.string.session_arrow_down)
    val l10nArrowRight = stringResource(Res.string.session_arrow_right)
    val l10nBackspace = stringResource(Res.string.session_backspace)
    val l10nEnter = stringResource(Res.string.session_enter)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            RemoteAccessoryKey("↑", l10nArrowUp, enabled, modifier = Modifier.width(48.dp), repeatable = repeatable, resetKey = resetKey) {
                onKey(0x26)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                listOf(
                    Triple("←", l10nArrowLeft, 0x25),
                    Triple("↓", l10nArrowDown, 0x28),
                    Triple("→", l10nArrowRight, 0x27),
                ).forEach { (label, name, code) ->
                    RemoteAccessoryKey(
                        label,
                        name,
                        enabled,
                        modifier = Modifier.width(48.dp),
                        repeatable = repeatable,
                        resetKey = resetKey,
                    ) {
                        onKey(code)
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            RemoteAccessoryKey(
                "⌫",
                l10nBackspace,
                enabled,
                modifier = Modifier.width(48.dp),
                repeatable = repeatable,
                resetKey = resetKey,
            ) {
                onKey(0x08)
            }
            RemoteAccessoryKey("↵", l10nEnter, enabled, modifier = Modifier.width(48.dp)) { onKey(0x0D) }
        }
    }
}

@Composable
internal fun RemoteAccessoryKey(
    label: String,
    name: String,
    enabled: Boolean,
    selected: Boolean? = null,
    modifier: Modifier = Modifier,
    repeatable: () -> Boolean = { false },
    resetKey: Any? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val latestClick by rememberUpdatedState(onClick)
    val latestRepeatable by rememberUpdatedState(repeatable)
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var repeated by remember { mutableStateOf(false) }
    // The button owns tap/accessibility activation. Only long presses add strokes,
    // and the eventual release click is suppressed after the first repeat.
    LaunchedEffect(interactions, enabled, windowFocused, resetKey) {
        var repeatJob: Job? = null
        try {
            interactions.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> {
                        repeatJob?.cancel()
                        repeated = false
                        // Capture eligibility before one-shot modifiers can clear.
                        if (enabled && windowFocused && latestRepeatable()) {
                            repeatJob = launch {
                                delay(400)
                                repeat(160) {
                                    // Bound accidental holds to roughly ten seconds.
                                    // Read selection now: a modifier click can precede the next
                                    // composition, and sending would consume its one-shot state.
                                    if (!latestRepeatable()) return@launch
                                    repeated = true
                                    latestClick()
                                    delay(60)
                                }
                            }
                        }
                    }
                    is PressInteraction.Release -> repeatJob?.cancel()
                    is PressInteraction.Cancel -> {
                        repeatJob?.cancel()
                        repeated = false
                    }
                }
            }
        } finally {
            repeatJob?.cancel()
        }
    }
    OmarchyTextButton(
        onClick = {
            // Explicit button/accessibility activation is input intent even
            // before the window-focus observer catches up. Focus still stops repeats.
            if (!repeated) latestClick()
            repeated = false
        },
        interactionSource = interactions,
        enabled = enabled,
        shape = RectangleShape,
        modifier = modifier.widthIn(min = 48.dp).heightIn(min = 48.dp).semantics {
            contentDescription = name
            if (selected != null) this.selected = selected
        },
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
        colors = ButtonDefaults.textButtonColors(
            containerColor = if (selected == true) colors.primary.copy(alpha = 0.18f) else colors.onSurface.copy(alpha = 0.05f),
            contentColor = if (selected == true) colors.primary else colors.onSurface,
        ),
    ) { Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1) }
}
