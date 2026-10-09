package com.lumina.ui.components.session

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.home.OmarchyHomeIcons

/** What a one-finger drag on the pad does: move the pointer, or Hyprland's Super+drag. */
internal enum class TrackpadDrag(val label: String, val hint: String) {
    Pointer("Pointer", "Drag to move · tap to click · two fingers to scroll or right-click · three to switch workspace"),
    Move("Move", "Drag to move the window under the pointer"),
    Resize("Resize", "Drag to resize the window under the pointer"),
}

/** Hyprland's default `bindm`: Super with the left button moves a window, with the right one resizes it. */
private const val SUPER_KEY = 91
private const val LEFT_BUTTON = 0
private const val RIGHT_BUTTON = 1
private const val DRAG_GAIN = 1.6f

/**
 * The phone as a laptop: the picture on top, a trackpad under your thumb. Pointer mode is
 * the full trackpad (inertia, tap to click, two-finger scroll and right-click, three-finger
 * workspace swipes); Move and Resize turn a drag into Hyprland's Super+drag, so a window
 * can be thrown around with one thumb.
 */
@Composable
internal fun CompanionTrackpadPanel(
    videoSize: Size,
    enabled: Boolean,
    onInput: (List<SunshineInputEvent>) -> Unit,
    onWorkspaceSwipe: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onKeyboard: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    var drag by rememberSaveable { mutableStateOf(TrackpadDrag.Pointer) }
    var padSize by remember { mutableStateOf(Size.Zero) }
    val send by rememberUpdatedState(onInput)
    val swipe by rememberUpdatedState(onWorkspaceSwipe)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(6.dp),
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant),
        shadowElevation = 8.dp,
    ) {
        Column(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 12.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(OmarchyHomeIcons.Trackpad, "Trackpad", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                Box(Modifier.weight(1f).padding(start = 10.dp)) { DragModes(drag, enabled) { drag = it } }
                // Straight to typing, the way a laptop's keyboard sits above its trackpad.
                if (onKeyboard != null) {
                    IconButton(onClick = onKeyboard) {
                        Icon(OmarchyHomeIcons.Keyboard, "Keyboard", Modifier.size(20.dp))
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(OmarchyHomeIcons.Close, "Close trackpad", Modifier.size(18.dp))
                }
            }
            val active = drag != TrackpadDrag.Pointer
            val border by animateColorAsState(if (active) colors.primary else colors.outlineVariant, label = "pad-border")
            Box(
                Modifier
                    .padding(end = 8.dp, top = 4.dp)
                    .fillMaxWidth()
                    .height(220.dp)
                    .background(colors.onSurface.copy(alpha = if (active) 0.06f else 0.035f), RoundedCornerShape(10.dp))
                    .border(1.dp, border, RoundedCornerShape(10.dp))
                    .onSizeChanged { padSize = Size(it.width.toFloat(), it.height.toFloat()) }
                    .semantics { contentDescription = "Trackpad, ${drag.label.lowercase()} mode" }
                    .then(
                        when {
                            !enabled -> Modifier
                            drag == TrackpadDrag.Pointer -> Modifier.sunshineGestures(
                                SunshinePointerMode.Trackpad,
                                padSize,
                                videoSize,
                                SunshineViewportTransform(),
                            ) { gesture ->
                                if (gesture is SunshineGestureEvent.WorkspaceSwipe) {
                                    swipe(gesture.direction)
                                } else {
                                    gesture.toSunshineInput()?.let { send(listOf(it)) }
                                }
                            }
                            else -> Modifier.pointerInput(drag) {
                                val button = if (drag == TrackpadDrag.Move) LEFT_BUTTON else RIGHT_BUTTON
                                awaitEachGesture {
                                    val down = awaitFirstDown()
                                    down.consume()
                                    send(listOf(SunshineInputEvent.Key(SUPER_KEY, true), SunshineInputEvent.Button(button, true)))
                                    var last = down.position
                                    try {
                                        while (true) {
                                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                            if (!change.pressed) break
                                            val delta: Offset = change.position - last
                                            last = change.position
                                            if (delta != Offset.Zero) {
                                                send(listOf(SunshineInputEvent.MoveRelative(delta.x * DRAG_GAIN, delta.y * DRAG_GAIN)))
                                            }
                                            change.consume()
                                        }
                                    } finally {
                                        // Always let go, even if the gesture is cancelled mid-drag.
                                        send(listOf(SunshineInputEvent.Button(button, false), SunshineInputEvent.Key(SUPER_KEY, false)))
                                    }
                                }
                            }
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    drag.hint,
                    Modifier.padding(horizontal = 28.dp),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                    color = colors.onSurfaceVariant.copy(alpha = 0.7f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun DragModes(selected: TrackpadDrag, enabled: Boolean, onSelect: (TrackpadDrag) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.border(1.dp, colors.outlineVariant, RoundedCornerShape(4.dp)),
        horizontalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        TrackpadDrag.entries.forEach { mode ->
            val on = mode == selected
            Box(
                Modifier
                    .heightIn(min = 36.dp)
                    .semantics { this.selected = on }
                    .background(if (on) colors.primary.copy(alpha = 0.16f) else colors.surfaceContainerHigh)
                    .clickable(enabled = enabled, role = Role.Tab) { onSelect(mode) }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    mode.label,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = if (on) FontWeight.Bold else FontWeight.Normal),
                    color = if (on) colors.primary else colors.onSurfaceVariant,
                )
            }
        }
    }
}
