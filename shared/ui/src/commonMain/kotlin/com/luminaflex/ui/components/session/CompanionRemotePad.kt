package com.luminaflex.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionPreview
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.engine.sunshine.SunshineStreamController
import com.luminaflex.engine.sunshine.SunshineStreamState
import com.luminaflex.engine.sunshine.SunshineStreamPhase
import kotlin.math.abs

/** Discrete navigation, not mouse emulation: one completed swipe sends one action. */
@Composable
internal fun CompanionRemotePad(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    compact: Boolean = false,
    onPreview: () -> Unit = {},
    preview: DesktopCompanionPreview? = null,
    previewLoading: Boolean = false,
    previewError: String? = null,
    sunshineController: SunshineStreamController? = null,
    sunshineState: SunshineStreamState = SunshineStreamState(),
    sunshineIdentityAvailable: Boolean = false,
    sunshinePairing: Boolean = false,
    sunshinePairingPin: String? = null,
    sunshineHost: String? = null,
    sunshineError: String? = null,
    onProbeSunshine: () -> Unit = {},
    onBeginSunshinePairing: () -> Unit = {},
    onCancelSunshinePairing: () -> Unit = {},
    onStartSunshine: () -> Unit = {},
    onStopSunshine: () -> Unit = {},
    bounded: Boolean = false,
    landscapeHeight: Dp? = null,
    onOverview: () -> Unit,
) {
    var inApp by rememberSaveable { mutableStateOf("remote_navigation" in snapshot.capabilities) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var pointerControls by rememberSaveable { mutableStateOf(true) }
    var pointerMode by rememberSaveable { mutableStateOf(SunshinePointerMode.Trackpad) }
    var viewportTransform by remember(sunshineController) { mutableStateOf(SunshineViewportTransform()) }
    val live = sunshineController != null && sunshineState.phase !in setOf(SunshineStreamPhase.IDLE, SunshineStreamPhase.FAILED)
    val pointerEnabled = enabled && sunshineState.phase == SunshineStreamPhase.STREAMING
    val showPointerControls = live && pointerControls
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
    val density = LocalDensity.current.density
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
        val currentWorkspaces = latestSnapshot.workspaces.distinctBy { it.id }.sortedBy { it.id }
        if (latestEnabled && latestSnapshot.supported && index in currentWorkspaces.indices) {
            latestInvoke(DesktopCompanionAction("workspace", currentWorkspaces[index].id.toString()))
        }
    }

    LaunchedEffect(focused?.address, "focused_preview" in snapshot.capabilities) {
        if (focused != null && "focused_preview" in snapshot.capabilities) onPreview()
    }
    BoxWithConstraints(Modifier.then(if (bounded) Modifier.fillMaxSize() else Modifier.fillMaxWidth())) {
    val viewportHeight = if (live && bounded) minOf(maxWidth * (9f / 16f) + 48.dp, maxHeight * 0.42f) else if (bounded) (maxHeight * 0.23f).coerceIn(100.dp, 180.dp) else 180.dp
    val renderPreview: @Composable (Modifier) -> Unit = { viewportModifier ->
        CompanionPreviewViewport(
            preview = preview, focused = focused, loading = previewLoading, error = previewError,
            available = "focused_preview" in snapshot.capabilities, expanded = expanded,
            onRefresh = onPreview, onExpand = { expanded = !expanded },
            sunshineController = sunshineController, sunshineState = sunshineState,
            sunshineIdentityAvailable = sunshineIdentityAvailable, sunshinePairing = sunshinePairing, sunshinePairingPin = sunshinePairingPin, sunshineHost = sunshineHost,
            sunshineError = sunshineError, onProbeSunshine = onProbeSunshine,
            onBeginSunshinePairing = onBeginSunshinePairing, onCancelSunshinePairing = onCancelSunshinePairing,
            onStartSunshine = onStartSunshine, onStopSunshine = onStopSunshine,
            inputEnabled = pointerEnabled, pointerMode = pointerMode,
            liveTransform = viewportTransform, onLiveTransform = { viewportTransform = it },
            modifier = viewportModifier,
        )
    }
    if (landscapeHeight != null && showPointerControls) {
        Row(Modifier.fillMaxWidth().height(landscapeHeight.coerceAtLeast(220.dp)), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            renderPreview(Modifier.weight(1.2f).fillMaxHeight())
            CompanionStreamControls(
                mode = pointerMode, onMode = { pointerMode = it },
                transform = viewportTransform, onTransform = { viewportTransform = it },
                enabled = pointerEnabled, onInput = { sunshineController?.sendInput(it) },
                onOmarchy = { pointerControls = false }, onOverview = onOverview,
                modifier = Modifier.weight(1f).fillMaxHeight(), compact = true,
            )
        }
        return@BoxWithConstraints
    }
    Column(Modifier.fillMaxWidth().then(if (bounded) Modifier.fillMaxHeight() else Modifier), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        renderPreview(if ((expanded || showPointerControls) && bounded) Modifier.weight(1f) else Modifier.height(if (expanded || showPointerControls) 240.dp else viewportHeight))
        if (showPointerControls) {
            CompanionStreamControls(
                mode = pointerMode, onMode = { pointerMode = it; if (it == SunshinePointerMode.Touch) expanded = true },
                transform = viewportTransform, onTransform = { viewportTransform = it },
                enabled = pointerEnabled, onInput = { sunshineController?.sendInput(it) },
                onOmarchy = { pointerControls = false }, onOverview = onOverview,
                modifier = Modifier.fillMaxWidth(), compact = true,
            )
            return@Column
        }
        if (live) TextButton(onClick = { pointerControls = true }) { Text("Touch & trackpad") }
        if (bounded && !expanded) Spacer(Modifier.weight(1f))
        if (!inApp && !expanded) CompanionWindowCarousel(snapshot, enabled, invoke)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(false to "Windows", true to "In app").forEach { (mode, label) ->
                val selected = inApp == mode
                Surface(
                    onClick = { inApp = mode }, enabled = !mode || keyboardAvailable,
                    color = if (selected) colors.primary.copy(alpha = 0.12f) else Color.Transparent,
                    shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f).semantics { stateDescription = if (selected) "Selected" else "Not selected" },
                ) {
                    Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Icon(if (mode) Icons.Rounded.TouchApp else Icons.Rounded.DesktopWindows, null, Modifier.size(18.dp), tint = if (selected) colors.primary else colors.onSurfaceVariant)
                        Spacer(Modifier.width(8.dp))
                        Text(label, style = MaterialTheme.typography.labelLarge, color = if (selected) colors.primary else colors.onSurfaceVariant)
                    }
                }
            }
        }

        Box(
            Modifier.fillMaxWidth().height(if (expanded) 164.dp else if (compact) 164.dp else 232.dp).clip(RoundedCornerShape(24.dp))
                .background(colors.onSurface.copy(alpha = if (padEnabled) 0.055f else 0.025f))
                .pointerInput(inApp, padEnabled, focused?.address) {
                    if (!padEnabled) return@pointerInput
                    try {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            val start = down.position
                            var current = start
                            var moved = false
                            var cancelled = false
                            var releasedInside = false
                            while (!cancelled) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (event.changes.any { it.id != down.id && it.pressed }) {
                                    cancelled = true
                                    break
                                }
                                current = change.position
                                finger = current
                                val released = change.changedToUpIgnoreConsumed()
                                if ((current - start).getDistance() > viewConfiguration.touchSlop) {
                                    moved = true
                                }
                                if (moved) change.consume()
                                if (released) {
                                    releasedInside = current.x in 0f..size.width.toFloat() && current.y in 0f..size.height.toFloat()
                                    break
                                }
                                if (!change.pressed) {
                                    cancelled = true
                                    break
                                }
                            }
                            if (!cancelled && moved && releasedInside) {
                                companionRemoteDirection(current.x - start.x, current.y - start.y, threshold)?.let(::dispatch)
                            }
                            finger = null
                        }
                    } finally {
                        finger = null
                    }
                }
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
                            if (!cancelled && releasedInside && !moved) select()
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
            FilledTonalButton(onClick = ::select, enabled = padEnabled, modifier = Modifier.align(Alignment.Center).heightIn(min = 56.dp), colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.primary.copy(alpha = 0.12f), contentColor = colors.primary)) {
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
                listOf("escape" to "Esc", "tab" to "Tab", "backspace" to "Backspace").forEach { (key, label) ->
                    TextButton(onClick = { dispatch(key) }, enabled = padEnabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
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
        Surface(
            color = Color.Transparent,
            modifier = Modifier.semantics { contentDescription = "Workspace switcher. Swipe left or right to change workspace." },
        ) {
            Row(
                Modifier.fillMaxWidth().pointerInput(workspaces.map { it.id }, enabled, snapshot.supported) {
                    var distance = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { distance = 0f },
                        onDragCancel = { distance = 0f },
                        onDragEnd = {
                            val currentWorkspaces = latestSnapshot.workspaces.distinctBy { it.id }.sortedBy { it.id }
                            val currentIndex = currentWorkspaces.indexOfFirst { it.active }.takeIf { it >= 0 }
                            companionWorkspaceTargetIndex(currentIndex, distance / density, currentWorkspaces.size)?.let(::switchWorkspace)
                            distance = 0f
                        },
                        onHorizontalDrag = { change, amount ->
                            if (latestEnabled && latestSnapshot.supported) {
                                change.consume()
                                distance += amount
                            }
                        },
                    )
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { switchWorkspace(workspaceIndex - 1) }, enabled = enabled && snapshot.supported && workspaceIndex > 0) {
                    Icon(Icons.Rounded.ChevronLeft, "Previous workspace")
                }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(workspace?.let { "${it.id} · ${it.name}" } ?: "No active workspace", style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Swipe to switch", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
                IconButton(onClick = { switchWorkspace(workspaceIndex + 1) }, enabled = enabled && snapshot.supported && workspaceIndex >= 0 && workspaceIndex < workspaces.lastIndex) {
                    Icon(Icons.Rounded.ChevronRight, "Next workspace")
                }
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
