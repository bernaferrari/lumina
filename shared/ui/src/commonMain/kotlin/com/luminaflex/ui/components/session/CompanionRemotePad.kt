package com.luminaflex.ui.components.session

import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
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

/** Window browsing and workspace control; direct app input stays on the video. */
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
    var expanded by rememberSaveable { mutableStateOf(false) }
    var moreMenuExpanded by rememberSaveable { mutableStateOf(false) }
    var showKeyboard by remember { mutableStateOf(false) }
    var semanticSplit by rememberSaveable { mutableStateOf(0.5f) }
    var pointerControls by rememberSaveable { mutableStateOf(true) }
    var pointerMode by rememberSaveable { mutableStateOf(SunshinePointerMode.Trackpad) }
    var viewportTransform by remember(sunshineController) { mutableStateOf(SunshineViewportTransform()) }
    val live = sunshineController != null && sunshineState.phase !in setOf(SunshineStreamPhase.IDLE, SunshineStreamPhase.FAILED)
    val pointerEnabled = enabled && sunshineState.phase == SunshineStreamPhase.STREAMING
    val showPointerControls = live && pointerControls
    val latestSnapshot by rememberUpdatedState(snapshot)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestInvoke by rememberUpdatedState(invoke)
    CompanionStreamKeyboard(visible = showKeyboard && pointerEnabled, onDismiss = { showKeyboard = false }, onInput = { sunshineController?.sendInput(it) })
    val focused = snapshot.windows.firstOrNull { it.focused }
    val workspaces = snapshot.workspaces.distinctBy { it.id }.sortedBy { it.id }
    val workspaceIndex = workspaces.indexOfFirst { it.active }
    val workspace = workspaces.getOrNull(workspaceIndex)
    val density = LocalDensity.current.density
    val colors = MaterialTheme.colorScheme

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
    val maxSplit = (1f - 340f / maxHeight.value.coerceAtLeast(1f)).coerceIn(0.2f, 0.7f)
    val effectiveSplit = semanticSplit.coerceIn(0.2f, maxSplit)
    val hasPreview = live || "focused_preview" in snapshot.capabilities
    val containerHeightPx = maxHeight.value * density
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(colors.onSurface.copy(alpha = 0.045f)).then(if (landscapeHeight != null && showPointerControls) Modifier.height(landscapeHeight.coerceAtLeast(220.dp)) else if (bounded && hasPreview) Modifier.fillMaxHeight() else Modifier), verticalArrangement = Arrangement.spacedBy(0.dp)) {
        renderPreview(if (splitLayout) Modifier.height(if (hasPreview) availableHeight * effectiveSplit else 112.dp) else if ((expanded || showPointerControls) && (bounded || landscapeHeight != null && showPointerControls)) Modifier.weight(1f) else Modifier.height(if (expanded || showPointerControls) 240.dp else viewportHeight))
        if (splitLayout && hasPreview) {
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

        Column(
            Modifier.fillMaxWidth().then(if (bounded && !expanded && hasPreview) Modifier.weight(1f) else Modifier).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            CompanionWindowCarousel(snapshot, enabled, invoke)
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOverview, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Icon(Icons.Rounded.Dashboard, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Arrange")
                }
                val fullscreen = companionQuickAction(snapshot, enabled, "semantic:fullscreen")
                OutlinedButton(onClick = { companionQuickAction(latestSnapshot, latestEnabled, "semantic:fullscreen")?.let(latestInvoke) },
                    enabled = fullscreen != null, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Icon(Icons.Rounded.Fullscreen, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Fullscreen")
                }
            }
            if (!enabled) Text("Controls paused", modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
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
                }
                IconButton(onClick = { switchWorkspace(workspaceIndex + 1) }, enabled = enabled && snapshot.supported && workspaceIndex >= 0 && workspaceIndex < workspaces.lastIndex) {
                    Icon(Icons.Rounded.ChevronRight, "Next workspace")
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text("Windows", modifier = Modifier.padding(start = 16.dp), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        if (live) {
            IconButton(onClick = { showKeyboard = true }, enabled = pointerEnabled) { Icon(Icons.Rounded.Keyboard, "Desktop keyboard") }
            IconButton(onClick = { pointerControls = true }) { Icon(Icons.Rounded.TouchApp, "Control directly on video") }
        }
        Box {
            TextButton(onClick = { moreMenuExpanded = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(Icons.Rounded.MoreHoriz, "More controls")
            }
            DropdownMenu(expanded = moreMenuExpanded, onDismissRequest = { moreMenuExpanded = false }) {
                if (splitLayout && hasPreview) {
                    DropdownMenuItem(text = { Text("More controls") }, onClick = { semanticSplit = .33f; moreMenuExpanded = false })
                    DropdownMenuItem(text = { Text("Balanced preview") }, onClick = { semanticSplit = .5f; moreMenuExpanded = false })
                    DropdownMenuItem(text = { Text("More preview") }, onClick = { semanticSplit = .67f; moreMenuExpanded = false })
                    HorizontalDivider()
                }
                val floatAction = companionQuickAction(snapshot, enabled, "semantic:floating")
                DropdownMenuItem(text = { Text(if (focused?.floating == true) "Tile window" else "Float window") },
                    enabled = floatAction != null,
                    onClick = { companionQuickAction(latestSnapshot, latestEnabled, "semantic:floating")?.let(latestInvoke); moreMenuExpanded = false })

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
