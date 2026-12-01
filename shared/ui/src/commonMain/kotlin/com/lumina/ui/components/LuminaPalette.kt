package com.lumina.ui.components

import com.lumina.ui.theme.LuminaCorners
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import com.lumina.ui.platform.prefersOnScreenKeyboard
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lumina.ui.res.Res
import com.lumina.ui.res.close
import com.lumina.ui.security.LocalAppPrivacyLocked
import org.jetbrains.compose.resources.stringResource

/**
 * The one Raycast-style palette frame Lumina uses at home and in a session: it drops
 * from the top, has no title bar (the field is the title), and ends with a key-hint line.
 */
@Composable
internal fun LuminaPaletteFrame(
    onDismiss: () -> Unit,
    footer: String,
    onSearchKey: (KeyEvent) -> Boolean,
    searchField: @Composable (Modifier) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalAppPrivacyLocked.current) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    Dialog(onDismissRequest = onDismiss, properties = remember { DialogProperties(usePlatformDefaultWidth = false) }) {
        val keyboardHints = !prefersOnScreenKeyboard || LocalInputModeManager.current.inputMode == InputMode.Keyboard
        var searchFocused by remember { mutableStateOf(false) }
        BoxWithConstraints(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.matchParentSize().pointerInput(onDismiss) { detectTapGestures { onDismiss() } })
            val showHints = keyboardHints && maxHeight >= 500.dp
            val topInset = if (maxHeight < 500.dp || maxWidth < 600.dp) 12.dp else 72.dp
            Surface(
                Modifier.padding(start = 16.dp, end = 16.dp, top = topInset, bottom = 12.dp)
                    .widthIn(max = 620.dp).fillMaxWidth()
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                            onDismiss()
                            true
                        } else {
                            searchFocused && onSearchKey(event)
                        }
                    },
                shape = LuminaCorners.Pane,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            searchField(Modifier.onFocusChanged { searchFocused = it.isFocused })
                        }
                        OmarchyTextButton(onClick = onDismiss) { Text(stringResource(Res.string.close)) }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Column(Modifier.weight(1f, fill = false)) { content() }
                    if (showHints) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text(
                            footer,
                            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/** One palette result: leading glyph, title and detail, and a quiet kind label on the right. */
@Composable
internal fun LuminaPaletteRow(
    title: String,
    detail: String?,
    trailing: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    trailingAccent: Boolean = false,
    /** The search query: where it appears in the title, it's drawn in the accent. */
    highlight: String = "",
    leading: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp)
            .background(if (selected) colors.primary.copy(alpha = 0.14f) else colors.surfaceContainerLow)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                highlighted(title, highlight, colors.primary),
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            detail?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            trailing,
            style = MaterialTheme.typography.labelSmall,
            color = if (trailingAccent) colors.primary else colors.onSurfaceVariant,
        )
    }
}

/** [text] with each case-insensitive occurrence of [query] drawn in [accent] and a little bolder. */
internal fun highlighted(
    text: String,
    query: String,
    accent: androidx.compose.ui.graphics.Color,
): androidx.compose.ui.text.AnnotatedString {
    val needle = query.trim()
    if (needle.isEmpty()) return androidx.compose.ui.text.AnnotatedString(text)
    return androidx.compose.ui.text.buildAnnotatedString {
        var start = 0
        while (start <= text.length) {
            val hit = text.indexOf(needle, start, ignoreCase = true)
            if (hit < 0) break
            append(text.substring(start, hit))
            withStyle(androidx.compose.ui.text.SpanStyle(color = accent, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)) {
                append(text.substring(hit, hit + needle.length))
            }
            start = hit + needle.length
        }
        append(text.substring(start.coerceAtMost(text.length)))
    }
}
