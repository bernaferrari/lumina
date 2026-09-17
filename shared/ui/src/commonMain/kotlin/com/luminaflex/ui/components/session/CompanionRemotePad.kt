package com.luminaflex.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import kotlin.math.abs

/** Discrete navigation, not mouse emulation: one completed swipe sends one action. */
@Composable
internal fun CompanionRemotePad(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    compact: Boolean = false,
    onPreview: () -> Unit = {},
    onOverview: () -> Unit,
) {
    var inApp by rememberSaveable { mutableStateOf("remote_navigation" in snapshot.capabilities) }
    var finger by remember { mutableStateOf<Offset?>(null) }
    val latestSnapshot by rememberUpdatedState(snapshot)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestInvoke by rememberUpdatedState(invoke)
    val latestOverview by rememberUpdatedState(onOverview)
    val keyboardAvailable = "remote_navigation" in snapshot.capabilities
    val padEnabled = enabled && (!inApp || keyboardAvailable)
    val focused = snapshot.windows.firstOrNull { it.focused }
    val workspaces = snapshot.workspaces.distinctBy { it.id }.sortedBy { it.id }
    val workspaceIndex = workspaces.indexOfFirst { it.active }
    val workspace = workspaces.getOrNull(workspaceIndex)
    val threshold = with(LocalDensity.current) { 36.dp.toPx() }
    val haptic = LocalHapticFeedback.current
    val colors = MaterialTheme.colorScheme

    fun dispatch(key: String) {
        companionRemoteAction(latestSnapshot, latestEnabled, inApp, key)?.let {
            latestInvoke(it)
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }
    fun select() {
        if (!latestEnabled) return
        if (inApp) dispatch("enter") else latestOverview()
    }
    fun switchWorkspace(index: Int) {
        if (latestEnabled && index in workspaces.indices) {
            latestInvoke(DesktopCompanionAction("workspace", workspaces[index].id.toString()))
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (!inApp) CompanionWindowCarousel(snapshot, enabled, invoke)
        else Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(focused?.app?.ifBlank { "Your desktop" } ?: "Your desktop", style = MaterialTheme.typography.headlineSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(focused?.title?.ifBlank { "Ready to navigate" } ?: "Ready to navigate", style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !inApp, onClick = { inApp = false }, label = { Text("Windows") }, modifier = Modifier.heightIn(min = 48.dp))
            FilterChip(selected = inApp, onClick = { inApp = true }, enabled = keyboardAvailable,
                label = { Text("In app") }, modifier = Modifier.heightIn(min = 48.dp))
            if ("focused_preview" in snapshot.capabilities) {
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onPreview, enabled = focused != null) { Icon(Icons.Rounded.PhotoCamera, "Preview current app") }
            }
        }
        Box(
            Modifier.fillMaxWidth().height(if (compact) { if (inApp) 196.dp else 164.dp } else { if (inApp) 264.dp else 228.dp }).clip(RoundedCornerShape(24.dp))
                .background(colors.onSurface.copy(alpha = if (padEnabled) 0.055f else 0.025f))
                .semantics { contentDescription = if (inApp) "App navigation touchpad. Swipe for arrow keys; tap for Enter." else "Window navigation touchpad. Swipe to focus a window; tap for overview." },
        ) {
            Canvas(
                Modifier.fillMaxSize().pointerInput(inApp, padEnabled, focused?.address) {
                    if (!padEnabled) return@pointerInput
                    try {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            val start = down.position
                            var current = start
                            var moved = false
                            var cancelled = false
                            var releasedInside = false
                            while (!cancelled) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (event.changes.any { it.id != down.id && it.pressed }) {
                                    cancelled = true
                                    break
                                }
                                if (change.isConsumed) {
                                    cancelled = true
                                    break
                                }
                                current = change.position
                                if ((current - start).getDistance() > viewConfiguration.touchSlop) moved = true
                                finger = current
                                if (change.changedToUp()) {
                                    releasedInside = current.x in 0f..size.width.toFloat() && current.y in 0f..size.height.toFloat()
                                    break
                                }
                                if (!change.pressed) {
                                    cancelled = true
                                    break
                                }
                                change.consume()
                            }
                            finger = null
                            if (!cancelled && releasedInside) {
                                val delta = current - start
                                val direction = companionRemoteDirection(delta.x, delta.y, threshold)
                                if (direction != null) dispatch(direction) else if (!moved) select()
                            }
                        }
                    } finally {
                        finger = null
                    }
                },
            ) {
                finger?.let { drawCircle(colors.primary.copy(alpha = 0.16f), 32.dp.toPx(), it) }
            }
            IconButton(onClick = { dispatch("up") }, enabled = padEnabled, modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp)) {
                Icon(Icons.Rounded.KeyboardArrowUp, "Navigate up", tint = colors.onSurfaceVariant)
            }
            IconButton(onClick = { dispatch("down") }, enabled = padEnabled, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp)) {
                Icon(Icons.Rounded.KeyboardArrowDown, "Navigate down", tint = colors.onSurfaceVariant)
            }
            IconButton(onClick = { dispatch("left") }, enabled = padEnabled, modifier = Modifier.align(Alignment.CenterStart).padding(start = 8.dp)) {
                Icon(Icons.Rounded.ChevronLeft, "Navigate left", tint = colors.onSurfaceVariant)
            }
            IconButton(onClick = { dispatch("right") }, enabled = padEnabled, modifier = Modifier.align(Alignment.CenterEnd).padding(end = 8.dp)) {
                Icon(Icons.Rounded.ChevronRight, "Navigate right", tint = colors.onSurfaceVariant)
            }
            TextButton(onClick = ::select, enabled = padEnabled, modifier = Modifier.align(Alignment.Center).heightIn(min = 56.dp)) {
                Text(if (inApp) "Select" else "Overview", style = MaterialTheme.typography.titleMedium)
            }
        }
        Text(
            when {
                !enabled -> "Controls paused"
                inApp && !keyboardAvailable -> "In-app keys are unavailable for this window"
                inApp -> "Swipe to navigate · tap to select"
                else -> "Swipe between windows · tap for overview"
            },
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
        )
        if (inApp) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("escape" to "Esc", "tab" to "Tab", "backspace" to "Delete", "enter" to "Enter").forEach { (key, label) ->
                    OutlinedButton(onClick = { dispatch(key) }, enabled = padEnabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(4.dp)) { Text(label) }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOverview, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(4.dp)) {
                    Text("Arrange")
                }
                listOf("semantic:fullscreen" to "Fullscreen", "semantic:floating" to if (focused?.floating == true) "Tile" else "Float").forEach { (id, label) ->
                    val action = companionQuickAction(snapshot, enabled, id)
                    OutlinedButton(onClick = { companionQuickAction(latestSnapshot, latestEnabled, id)?.let(latestInvoke) },
                        enabled = action != null, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(4.dp)) {
                        Text(label, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        Surface(shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, colors.outlineVariant), color = Color.Transparent) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { switchWorkspace(workspaceIndex - 1) }, enabled = enabled && workspaceIndex > 0) {
                    Icon(Icons.Rounded.ChevronLeft, "Previous workspace")
                }
                Text(workspace?.let { "${it.id} · ${it.name}" } ?: "No active workspace", style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                IconButton(onClick = { switchWorkspace(workspaceIndex + 1) }, enabled = enabled && workspaceIndex >= 0 && workspaceIndex < workspaces.lastIndex) {
                    Icon(Icons.Rounded.ChevronRight, "Next workspace")
                }
            }
        }
    }
}

internal fun companionRemoteDirection(x: Float, y: Float, threshold: Float): String? {
    if (!x.isFinite() || !y.isFinite() || !threshold.isFinite() || threshold <= 0 || maxOf(abs(x), abs(y)) < threshold) return null
    return if (abs(x) > abs(y)) { if (x < 0) "left" else "right" } else { if (y < 0) "up" else "down" }
}

internal fun companionRemoteAction(snapshot: DesktopCompanionSnapshot, enabled: Boolean, inApp: Boolean, key: String): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported) return null
    val directions = setOf("up", "down", "left", "right")
    if (!inApp) return key.takeIf { it in directions }?.let { DesktopCompanionAction("focus_$it") }
    if ("remote_navigation" !in snapshot.capabilities || key !in directions + setOf("enter", "escape", "tab", "backspace")) return null
    return DesktopCompanionAction("remote_key", key)
}
