package com.luminaflex.ui.components.session

import androidx.compose.foundation.layout.*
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
    var options by remember { mutableStateOf(false) }
    var modes by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    fun click(button: Int) {
        onInput(SunshineInputEvent.Button(button, true))
        onInput(SunshineInputEvent.Button(button, false))
    }
    Box(modifier, contentAlignment = Alignment.BottomCenter) {
        Surface(shape = RoundedCornerShape(24.dp), color = colors.surfaceContainerHigh) {
            Row(
                Modifier.padding(horizontal = if (compact) 4.dp else 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    TextButton(onClick = { modes = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(mode.name, style = MaterialTheme.typography.labelLarge)
                        Icon(Icons.Rounded.KeyboardArrowDown, "Change pointer mode", Modifier.size(18.dp))
                    }
                    DropdownMenu(expanded = modes, onDismissRequest = { modes = false }) {
                        SunshinePointerMode.entries.forEach { item ->
                            DropdownMenuItem(
                                text = { Text(item.name) },
                                onClick = { onMode(item); modes = false },
                                trailingIcon = { if (mode == item) Icon(Icons.Rounded.Check, null) },
                                modifier = Modifier.semantics { selected = mode == item },
                            )
                        }
                    }
                }
                IconButton(onClick = { keyboard = true }, enabled = enabled) { Icon(Icons.Rounded.Keyboard, "Desktop keyboard and shortcuts") }
                IconButton(onClick = onOmarchy) { Icon(Icons.Rounded.Gamepad, "Open Hyprland remote") }
                Box {
                    IconButton(onClick = { options = true }) { Icon(Icons.Rounded.MoreHoriz, "More desktop controls") }
                    DropdownMenu(expanded = options, onDismissRequest = { options = false }) {
                        DropdownMenuItem(text = { Text("Fit desktop") }, enabled = transform.zoom > 1f,
                            onClick = { onTransform(SunshineViewportTransform()); options = false })
                        DropdownMenuItem(text = { Text("Click") }, enabled = enabled, onClick = { click(0); options = false })
                        DropdownMenuItem(text = { Text("Right-click") }, enabled = enabled, onClick = { click(1); options = false })
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text("Window overview") }, onClick = { options = false; onOverview() })
                        DropdownMenuItem(text = { Text("Gesture guide") }, onClick = { options = false; help = true })
                    }
                }
            }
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
