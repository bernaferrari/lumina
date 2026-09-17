package com.luminaflex.ui.components.session

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.sunshine.SunshineInputEvent

/** All held modifiers are released in reverse order, even for one-shot shortcuts. */
internal fun streamKeyChord(keyCode: Int, modifiers: Set<Int> = emptySet()): List<SunshineInputEvent> = buildList {
    modifiers.forEach { add(SunshineInputEvent.Key(it, true)) }
    add(SunshineInputEvent.Key(keyCode, true))
    add(SunshineInputEvent.Key(keyCode, false))
    modifiers.reversed().forEach { add(SunshineInputEvent.Key(it, false)) }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun CompanionStreamKeyboard(
    visible: Boolean,
    onDismiss: () -> Unit,
    onInput: (SunshineInputEvent) -> Unit,
) {
    if (!visible) return
    var text by remember { mutableStateOf("") }
    var modifiers by remember { mutableStateOf(emptySet<Int>()) }
    var moreKeys by remember { mutableStateOf(false) }
    fun key(code: Int) {
        streamKeyChord(code, modifiers).forEach(onInput)
        modifiers = emptySet()
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Keyboard", style = MaterialTheme.typography.titleLarge)
            Text("Navigation keys and shortcuts for your desktop.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(
                value = text, onValueChange = { if (it.length <= 1) text = it }, label = { Text("Shortcut key") },
                modifier = Modifier.fillMaxWidth(), minLines = 1, maxLines = 3,
                supportingText = { if (modifiers.isNotEmpty()) Text("Choose a key below, or type one letter or number for your shortcut.") },
            )
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Ctrl" to 0x11, "Alt" to 0x12, "Shift" to 0x10, "Super" to 0x5B).forEach { (label, code) ->
                    FilterChip(
                        selected = code in modifiers,
                        onClick = { modifiers = if (code in modifiers) modifiers - code else modifiers + code },
                        label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
            }
            Button(
                onClick = {
                    key(text.single().uppercaseChar().code)
                    text = ""
                },
                enabled = modifiers.isNotEmpty() && text.length == 1 && text.single().isLetterOrDigit() && text.single().code < 128,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("Send shortcut") }
            Text("Full text typing is not available yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("Esc" to 0x1B, "Tab" to 0x09, "⌫" to 0x08, "Enter" to 0x0D,
                    "←" to 0x25, "↑" to 0x26, "↓" to 0x28, "→" to 0x27).forEach { (label, code) ->
                    OutlinedButton(onClick = { key(code) }, modifier = Modifier.sizeIn(minWidth = 56.dp, minHeight = 48.dp), contentPadding = PaddingValues(horizontal = 12.dp)) { Text(label) }
                }
            }
            TextButton(onClick = { moreKeys = !moreKeys }) { Text(if (moreKeys) "Fewer keys" else "Function and navigation keys") }
            if (moreKeys) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                (listOf("Home" to 0x24, "End" to 0x23, "PgUp" to 0x21, "PgDn" to 0x22, "Delete" to 0x2E) +
                    (1..12).map { "F$it" to (0x6F + it) }).forEach { (label, code) ->
                    OutlinedButton(onClick = { key(code) }, modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 12.dp)) { Text(label) }
                }
            }
        }
    }
}
