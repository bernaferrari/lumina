package com.luminaflex.ui.components.session

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.sunshine.SunshineInputEvent

internal fun SunshineGestureEvent.toSunshineInput(): SunshineInputEvent = when (this) {
    is SunshineGestureEvent.MoveAbsolute -> SunshineInputEvent.MoveAbsolute(x, y)
    is SunshineGestureEvent.MoveRelative -> SunshineInputEvent.MoveRelative(dx, dy)
    is SunshineGestureEvent.Button -> SunshineInputEvent.Button(button, pressed)
    is SunshineGestureEvent.Scroll -> SunshineInputEvent.Scroll(dx, dy)
}

/** Input options for the video surface. Neither pointer mode creates a separate pad. */
@Composable
internal fun CompanionStreamControls(
    mode: SunshinePointerMode,
    onMode: (SunshinePointerMode) -> Unit,
    transform: SunshineViewportTransform,
    onTransform: (SunshineViewportTransform) -> Unit,
    enabled: Boolean,
    onInput: (SunshineInputEvent) -> Unit,
    onOmarchy: () -> Unit,
    onOverview: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    var keyboard by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    fun click(button: Int) {
        onInput(SunshineInputEvent.Button(button, true))
        onInput(SunshineInputEvent.Button(button, false))
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 8.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(SunshinePointerMode.Trackpad, SunshinePointerMode.Touch).forEach { item ->
                Surface(
                    onClick = { onMode(item) }, shape = RoundedCornerShape(12.dp),
                    color = if (mode == item) colors.primary.copy(alpha = 0.14f) else colors.surface,
                    contentColor = if (mode == item) colors.primary else colors.onSurfaceVariant,
                    modifier = Modifier.heightIn(min = 48.dp).semantics { selected = mode == item },
                ) { Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) { Text(item.name, style = MaterialTheme.typography.labelLarge) } }
            }
            TextButton(onClick = { onTransform(SunshineViewportTransform()) }, enabled = transform.zoom > 1f, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (transform.zoom > 1f) "${(transform.zoom * 100).toInt()}% · Fit" else "Fit")
            }
            IconButton(onClick = { keyboard = true }, enabled = enabled) { Icon(Icons.Rounded.Keyboard, "Open desktop keyboard") }
            IconButton(onClick = { help = true }) { Icon(Icons.Rounded.HelpOutline, "Touch gesture guide") }
        }
        Text(
            if (mode == SunshinePointerMode.Trackpad) "Swipe on the video to move · tap to click · two fingers to scroll"
            else "Tap the video to click · hold and move to drag · pinch to zoom",
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { click(0) }, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Click") }
            OutlinedButton(onClick = { click(1) }, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Right-click") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onOmarchy) { Text("Omarchy controls") }
            TextButton(onClick = onOverview) { Text("Windows") }
        }
    }
    CompanionStreamKeyboard(visible = keyboard && enabled, onDismiss = { keyboard = false }, onInput = onInput)
    if (help) AlertDialog(
        onDismissRequest = { help = false }, title = { Text("A desktop under your thumb") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Trackpad: swipe to move the pointer. A quick flick glides briefly; touch again to stop it. Tap to click; tap twice to double-click.")
            Text("Two fingers: scroll, or pinch to zoom. Tap with two fingers to right-click; three to middle-click.")
            Text("Drag: hold one finger still, then move. Lift to release.")
            Text("Touch: tap where you want to click. Two fingers pan or zoom the view.")
            Text("Fit restores the whole desktop. Keyboard includes Ctrl, Alt, Shift, Super, and function keys.")
        } }, confirmButton = { TextButton(onClick = { help = false }) { Text("Got it") } },
    )
}
