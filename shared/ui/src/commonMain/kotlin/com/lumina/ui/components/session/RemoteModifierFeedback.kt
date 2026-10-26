package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource

/** Physical-key feedback only. This never presses, releases, or latches a remote key. */
internal fun remoteModifiersForKeyEvent(event: KeyEvent): Set<RemoteModifier> {
    fun pressed(left: Key, right: Key, flag: Boolean): Boolean =
        if (event.key == left || event.key == right) event.type == KeyEventType.KeyDown else flag

    return buildSet {
        if (pressed(Key.CtrlLeft, Key.CtrlRight, event.isCtrlPressed)) add(RemoteModifier.Ctrl)
        if (pressed(Key.AltLeft, Key.AltRight, event.isAltPressed)) add(RemoteModifier.Alt)
        if (pressed(Key.ShiftLeft, Key.ShiftRight, event.isShiftPressed)) add(RemoteModifier.Shift)
        if (pressed(Key.MetaLeft, Key.MetaRight, event.isMetaPressed)) add(RemoteModifier.Super)
    }
}

/** All held modifiers get the same treatment, in the conventional chord reading order. */
@Composable
internal fun RemoteModifierBadge(modifiers: Set<RemoteModifier>, modifier: Modifier = Modifier) {
    val labels = listOf(RemoteModifier.Ctrl, RemoteModifier.Alt, RemoteModifier.Shift, RemoteModifier.Super)
        .filter { it in modifiers }
        .map { stringResource(it.label) }
    if (labels.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(4.dp),
        color = scheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, scheme.outlineVariant),
    ) {
        Text(
            labels.joinToString(" + "),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurface,
        )
    }
}
