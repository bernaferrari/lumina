package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaCorners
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
    onToggleDraft: (() -> Unit)? = null,
    drafting: Boolean = false,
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
    val repeatable = { selection.modifiers.isEmpty() }
    val space = stringResource(Res.string.sui_key_space)

    @Composable
    fun RowScope.modifiers() {
        RemoteModifier.entries.forEach { key ->
            val label = stringResource(key.label)
            RemoteAccessoryKey(label, label, enabled, key in selection.modifiers, Modifier.weight(1f)) {
                selection = selection.toggle(key)
                onTypingFocus()
            }
        }
    }

    @Composable
    fun RowScope.functionKey() {
        RemoteAccessoryKey(l10nFn, l10nFunctionAndNavigationKeys, enabled, functions, Modifier.weight(1f)) {
            functions = !functions
        }
    }

    @Composable
    fun RowScope.escapeAndTab() {
        RemoteAccessoryKey(l10nEsc, l10nEscape, enabled, modifier = Modifier.weight(1f)) { send(0x1B) }
        RemoteAccessoryKey(l10nTab, l10nTab, enabled, modifier = Modifier.weight(1f), repeatable = repeatable, resetKey = resetKey) {
            send(0x09)
        }
    }

    Column(modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // The four arrows stay together on the right at every width.
            // Below seven touch targets, move the modifiers onto their own row.
            val narrow = maxWidth < 48.dp * 7
            val gridWidth = maxOf(maxWidth, 48.dp * 6)
            Column(Modifier.horizontalScroll(rememberScrollState()).width(gridWidth)) {
                if (narrow) {
                    Row(Modifier.fillMaxWidth()) {
                        modifiers()
                        functionKey()
                    }
                }
                Row(Modifier.fillMaxWidth()) {
                    if (narrow) {
                        escapeAndTab()
                        RemoteAccessoryKey("↖", stringResource(Res.string.sui_key_home), enabled, modifier = Modifier.weight(1f)) {
                            send(0x24)
                        }
                    } else {
                        modifiers()
                    }
                    RemoteAccessoryKey(space, space, enabled, modifier = Modifier.weight(1f)) { send(0x20) }
                    if (narrow) {
                        RemoteAccessoryKey("↘", stringResource(Res.string.sui_key_end), enabled, modifier = Modifier.weight(1f)) {
                            send(0x23)
                        }
                    } else {
                        functionKey()
                    }
                    RemoteAccessoryKey(
                        "⌫", stringResource(Res.string.session_backspace), enabled,
                        modifier = Modifier.weight(1f), repeatable = repeatable, resetKey = resetKey,
                    ) { send(0x08) }
                }
                Row(Modifier.fillMaxWidth()) {
                    if (!narrow) escapeAndTab()
                    if (onToggleDraft != null) {
                        val label = stringResource(if (drafting) Res.string.fine_hide_text else Res.string.fine_compose_text)
                        RemoteAccessoryKey(label, label, enabled, drafting, Modifier.weight(1f), onClick = onToggleDraft)
                    } else {
                        RemoteAccessoryKey("↵", stringResource(Res.string.session_enter), enabled, modifier = Modifier.weight(1f)) {
                            send(0x0D)
                        }
                    }
                    RemoteArrowRow(enabled, repeatable, Modifier.weight(1f), resetKey, ::send)
                }
            }
        }
        if (functions) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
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
            Row(Modifier.horizontalScroll(rememberScrollState())) {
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

/** Show whole key labels at rest, even when the pinned arrows leave room for only two keys. */
@Composable
internal fun ScrollingShortcutKeys(modifier: Modifier, keys: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(modifier) {
        val visibleKeys = (maxWidth / 48.dp).toInt().coerceAtLeast(1)
        val keyWidth = (maxWidth / visibleKeys).coerceAtLeast(48.dp)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            keys(Modifier.width(keyWidth))
        }
    }
}

/** A single non-scrolling group. Each caller supplies the width of one key. */
@Composable
internal fun RemoteArrowRow(
    enabled: Boolean,
    repeatable: () -> Boolean,
    keyModifier: Modifier,
    resetKey: Any? = null,
    onKey: (Int) -> Unit,
) {
    listOf(
        Triple("←", Res.string.session_arrow_left, 0x25),
        Triple("↑", Res.string.session_arrow_up, 0x26),
        Triple("↓", Res.string.session_arrow_down, 0x28),
        Triple("→", Res.string.session_arrow_right, 0x27),
    ).forEach { (label, name, code) ->
        RemoteAccessoryKey(label, stringResource(name), enabled, modifier = keyModifier, repeatable = repeatable, resetKey = resetKey) {
            onKey(code)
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
    val pressed by interactions.collectIsPressedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    val active = selected == true
    val background = when {
        pressed -> colors.secondaryContainer
        active -> colors.primary
        hovered || focused -> colors.primaryContainer
        selected != null -> colors.surfaceContainerHighest
        else -> colors.surfaceContainerHigh
    }
    val ink = when {
        !enabled -> colors.onSurface.copy(alpha = 0.38f)
        pressed -> colors.onSecondaryContainer
        active -> colors.onPrimary
        hovered || focused -> colors.onPrimaryContainer
        else -> colors.onSurface
    }
    // The gap belongs to the touch target. Adjacent caps share a 4 dp gap in both axes.
    Box(
        modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .semantics {
                contentDescription = name
                if (selected != null) this.selected = selected
            }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = interactions,
                indication = null,
            ) {
                if (!repeated) latestClick()
                repeated = false
            }
            .padding(2.dp)
            .background(background, LuminaCorners.Pane)
            .padding(horizontal = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = ink,
            style = if (label.length == 1) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}
