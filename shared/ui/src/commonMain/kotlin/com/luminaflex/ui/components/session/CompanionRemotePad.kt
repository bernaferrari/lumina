package com.luminaflex.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.clickable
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
    var modeMenuExpanded by rememberSaveable { mutableStateOf(false) }
    var moreMenuExpanded by rememberSaveable { mutableStateOf(false) }
    var showKeyboard by remember { mutableStateOf(false) }
    var semanticSplit by rememberSaveable { mutableStateOf(0.5f) }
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
    CompanionStreamKeyboard(visible = showKeyboard && pointerEnabled, onDismiss = { showKeyboard = false }, onInput = { sunshineController?.sendInput(it) })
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
    val availableHeight = maxHeight
    val splitLayout = bounded && !showPointerControls && !expanded && landscapeHeight == null
    val maxSplit = (1f - 330f / maxHeight.value.coerceAtLeast(1f)).coerceIn(0.2f, 0.7f)
    val effectiveSplit = semanticSplit.coerceIn(0.2f, maxSplit)
    val containerHeightPx = maxHeight.value * density
    Column(Modifier.fillMaxWidth().then(if (landscapeHeight != null && showPointerControls) Modifier.height(landscapeHeight.coerceAtLeast(220.dp)) else if (bounded) Modifier.fillMaxHeight() else Modifier), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        renderPreview(if (splitLayout) Modifier.height(availableHeight * effectiveSplit) else if ((expanded || showPointerControls) && (bounded || landscapeHeight != null && showPointerControls)) Modifier.weight(1f) else Modifier.height(if (expanded || showPointerControls) 240.dp else viewportHeight))
        if (splitLayout) {
            Box(Modifier.fillMaxWidth().height(48.dp).pointerInput(containerHeightPx, maxSplit) {
                detectVerticalDragGestures { change, amount ->
                    change.consume()
                    semanticSplit = (semanticSplit + amount / containerHeightPx.coerceAtLeast(1f)).coerceIn(0.2f, maxSplit)
                }
            }.clickable { moreMenuExpanded = true }.semantics { contentDescription = "Resize preview and remote controls. Tap for split presets." }) {
                Surface(Modifier.align(Alignment.Center).size(width = 48.dp, height = 4.dp), shape = RoundedCornerShape(4.dp), color = colors.onSurface.copy(alpha = 0.24f)) {}
            }
        }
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



        Box(
            Modifier.fillMaxWidth().then(if (splitLayout) Modifier.weight(1f).heightIn(min = 120.dp) else if (bounded && !expanded) Modifier.weight(1f).heightIn(min = 120.dp) else Modifier.height(if (expanded || compact) 164.dp else 232.dp)).clip(RoundedCornerShape(24.dp))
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
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Box {
            val modeLabel = if (inApp) "In app" else "Windows"
            TextButton(onClick = { modeMenuExpanded = true }, enabled = true,
                modifier = Modifier.heightIn(min = 48.dp).semantics { stateDescription = "Current mode: $modeLabel" }) {
                Icon(if (inApp) Icons.Rounded.TouchApp else Icons.Rounded.DesktopWindows, "", Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp)); Text(modeLabel); Icon(Icons.Rounded.ExpandMore, "Choose mode")
            }
            DropdownMenu(expanded = modeMenuExpanded, onDismissRequest = { modeMenuExpanded = false }) {
                DropdownMenuItem(text = { Text("Windows") }, leadingIcon = { Icon(Icons.Rounded.DesktopWindows, null) }, onClick = { inApp = false; modeMenuExpanded = false })
                DropdownMenuItem(text = { Text("In app") }, leadingIcon = { Icon(Icons.Rounded.TouchApp, null) }, enabled = keyboardAvailable, onClick = { inApp = true; modeMenuExpanded = false })
            }
        }
        if (live) {
            IconButton(onClick = { showKeyboard = true }, enabled = pointerEnabled) { Icon(Icons.Rounded.Keyboard, "Desktop keyboard") }
            IconButton(onClick = { pointerControls = true }) { Icon(Icons.Rounded.TouchApp, "Control directly on video") }
        }
        Box {
            TextButton(onClick = { moreMenuExpanded = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(Icons.Rounded.MoreHoriz, "More controls"); Spacer(Modifier.width(6.dp)); Text("More")
            }
            DropdownMenu(expanded = moreMenuExpanded, onDismissRequest = { moreMenuExpanded = false }) {
                if (splitLayout) {
                    DropdownMenuItem(text = { Text("More controls") }, onClick = { semanticSplit = .33f; moreMenuExpanded = false })
                    DropdownMenuItem(text = { Text("Balanced preview") }, onClick = { semanticSplit = .5f; moreMenuExpanded = false })
                    DropdownMenuItem(text = { Text("More preview") }, onClick = { semanticSplit = .67f; moreMenuExpanded = false })
                    HorizontalDivider()
                }
                if (inApp) {
                    listOf("escape" to "Escape", "tab" to "Tab", "backspace" to "Backspace").forEach { (key, label) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = { dispatch(key); moreMenuExpanded = false }, enabled = padEnabled)
                    }
                } else {
                    DropdownMenuItem(text = { Text("Arrange") }, onClick = { onOverview(); moreMenuExpanded = false })
                    listOf("semantic:fullscreen" to "Fullscreen", "semantic:floating" to if (focused?.floating == true) "Tile" else "Float").forEach { (id, label) ->
                        val action = companionQuickAction(snapshot, enabled, id)
                        DropdownMenuItem(text = { Text(label) }, onClick = { companionQuickAction(latestSnapshot, latestEnabled, id)?.let(latestInvoke); moreMenuExpanded = false }, enabled = action != null)
                    }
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
                    Text(workspace?.let { if (it.name == it.id.toString()) "Workspace ${it.id}" else "${it.id} · ${it.name}" } ?: "No active workspace", style = MaterialTheme.typography.bodyMedium,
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
