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
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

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
    val pointerModeLabel: @Composable (SunshinePointerMode) -> String = { item ->
        stringResource(
            when (item) {
                SunshinePointerMode.Touch -> Res.string.companion_pointer_touch
                SunshinePointerMode.Trackpad -> Res.string.companion_pointer_trackpad
            },
        )
    }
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
                        Text(pointerModeLabel(mode), style = MaterialTheme.typography.labelLarge)
                        Icon(
                            Icons.Rounded.KeyboardArrowDown,
                            stringResource(Res.string.companion_pointer_mode_change_cd),
                            Modifier.size(18.dp),
                        )
                    }
                    DropdownMenu(expanded = modes, onDismissRequest = { modes = false }) {
                        SunshinePointerMode.entries.forEach { item ->
                            DropdownMenuItem(
                                text = { Text(pointerModeLabel(item)) },
                                onClick = {
                                    onMode(item)
                                    modes = false
                                },
                                trailingIcon = { if (mode == item) Icon(Icons.Rounded.Check, null) },
                                modifier = Modifier.semantics { selected = mode == item },
                            )
                        }
                    }
                }
                IconButton(onClick = { keyboard = true }, enabled = enabled) {
                    Icon(Icons.Rounded.Keyboard, stringResource(Res.string.companion_keyboard_cd))
                }
                IconButton(onClick = onOmarchy) {
                    Icon(Icons.Rounded.Gamepad, stringResource(Res.string.companion_omarchy_cd))
                }
                Box {
                    IconButton(onClick = { options = true }) {
                        Icon(Icons.Rounded.MoreHoriz, stringResource(Res.string.companion_more_controls_cd))
                    }
                    DropdownMenu(expanded = options, onDismissRequest = { options = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(Res.string.companion_fit_desktop)) },
                            enabled = transform.zoom > 1f,
                            onClick = {
                                onTransform(SunshineViewportTransform())
                                options = false
                            },
                        )
                        DropdownMenuItem(text = { Text(stringResource(Res.string.companion_click)) }, enabled = enabled, onClick = {
                            click(0)
                            options =
                                false
                        })
                        DropdownMenuItem(text = { Text(stringResource(Res.string.companion_right_click)) }, enabled = enabled, onClick = {
                            click(1)
                            options =
                                false
                        })
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text(stringResource(Res.string.companion_window_overview)) }, onClick = {
                            options = false
                            onOverview()
                        })
                        DropdownMenuItem(text = { Text(stringResource(Res.string.companion_gesture_guide)) }, onClick = {
                            options = false
                            help =
                                true
                        })
                    }
                }
            }
        }
    }
    CompanionStreamKeyboard(visible = keyboard && enabled, onDismiss = { keyboard = false }, onInput = onInput)
    if (help) {
        AlertDialog(
            onDismissRequest = { help = false },
            title = { Text(stringResource(Res.string.companion_gesture_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(Res.string.companion_gesture_trackpad))
                    Text(stringResource(Res.string.companion_gesture_two_fingers))
                    Text(stringResource(Res.string.companion_gesture_drag))
                    Text(stringResource(Res.string.companion_gesture_touch))
                    Text(stringResource(Res.string.companion_gesture_fit_keyboard))
                }
            },
            confirmButton = { TextButton(onClick = { help = false }) { Text(stringResource(Res.string.companion_got_it)) } },
        )
    }
}
