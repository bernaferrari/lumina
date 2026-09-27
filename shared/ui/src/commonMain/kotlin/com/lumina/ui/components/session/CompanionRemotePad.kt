package com.lumina.ui.components.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionPreview
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.LuminaChip
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource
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
    var semanticSplit by rememberSaveable { mutableStateOf(0.62f) }
    var pointerControls by rememberSaveable { mutableStateOf(true) }
    var pointerMode by rememberSaveable { mutableStateOf(SunshinePointerMode.Trackpad) }
    var viewportTransform by remember(sunshineController) { mutableStateOf(SunshineViewportTransform()) }
    val live = sunshineController != null && sunshineState.phase !in setOf(SunshineStreamPhase.IDLE, SunshineStreamPhase.FAILED)
    val pointerEnabled = enabled && sunshineState.phase == SunshineStreamPhase.STREAMING
    val keyboardGate = streamKeyboardGate(
        sessionInputEnabled = enabled,
        // This pad carries no session-connection route: its literal input needs the live stream.
        companionConnectionAvailable = false,
        controllerAvailable = sunshineController != null,
        streamLive = sunshineState.phase == SunshineStreamPhase.STREAMING,
    )
    val keyboardStateDescription = streamKeyboardStateDescription(keyboardGate)
    val showPointerControls = live && pointerControls
    val latestSnapshot by rememberUpdatedState(snapshot)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestInvoke by rememberUpdatedState(invoke)
    CompanionStreamKeyboard(
        visible = streamKeyboardVisibility(showKeyboard, keyboardGate),
        draft = "",
        onDraftChange = {},
        onDismiss = { showKeyboard = false },
        onInput = { sunshineController?.sendInput(it) },
        onSubmitText = if (keyboardGate.enabled && "paste_text" in snapshot.capabilities) {
            // Target-bound paste: bind to the focused-window identity so a
            // focus race is refused by the host instead of landing elsewhere.
            { text, onDecided ->
                val focused = latestSnapshot.windows.firstOrNull { it.focused }
                val generation = latestSnapshot.generation.takeIf { it > 0 }
                latestInvoke(
                    DesktopCompanionAction("paste_text", text).copy(
                        expectedTarget = focused?.address,
                        expectedTargetGeneration = focused?.address?.let { generation },
                    ),
                )
                onDecided(null)
            }
        } else {
            null
        },
        targetLabel = streamKeyboardTargetLabel(null, null, null),
    )
    val focused = snapshot.windows.firstOrNull { it.focused }
    val workspaces = snapshot.workspaces.distinctBy { it.id }.sortedBy { it.id }
    val workspaceIndex = workspaces.indexOfFirst { it.active }
    val activeWorkspace = workspaces.getOrNull(workspaceIndex)
    val density = LocalDensity.current.density
    val colors = MaterialTheme.colorScheme

    LaunchedEffect(focused?.address, "focused_preview" in snapshot.capabilities) {
        if (focused != null && "focused_preview" in snapshot.capabilities) onPreview()
    }
    BoxWithConstraints(Modifier.then(if (bounded) Modifier.fillMaxSize() else Modifier.fillMaxWidth())) {
        val viewportHeight = if (live &&
            bounded
        ) {
            minOf(maxWidth * (9f / 16f) + 48.dp, maxHeight * 0.42f)
        } else if (bounded) {
            (maxHeight * 0.23f).coerceIn(100.dp, 180.dp)
        } else {
            180.dp
        }
        val renderPreview: @Composable (Modifier) -> Unit = { viewportModifier ->
            CompanionPreviewViewport(
                preview = preview, focused = focused, loading = previewLoading, error = previewError,
                available = "focused_preview" in snapshot.capabilities, expanded = expanded,
                onRefresh = onPreview, onExpand = { expanded = !expanded },
                sunshineController = sunshineController, sunshineState = sunshineState,
                sunshineIdentityAvailable = sunshineIdentityAvailable,
                sunshinePairing = sunshinePairing,
                sunshinePairingPin = sunshinePairingPin,
                sunshineHost = sunshineHost,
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
        val maxSplit = (1f - 280f / maxHeight.value.coerceAtLeast(1f)).coerceIn(0.2f, 0.7f)
        val effectiveSplit = semanticSplit.coerceIn(0.2f, maxSplit)
        val hasPreview = live || "focused_preview" in snapshot.capabilities
        val containerHeightPx = maxHeight.value * density
        Column(
            Modifier.fillMaxWidth().then(
                if (landscapeHeight != null &&
                    showPointerControls
                ) {
                    Modifier.height(landscapeHeight.coerceAtLeast(220.dp))
                } else if (bounded &&
                    hasPreview
                ) {
                    Modifier.fillMaxHeight()
                } else {
                    Modifier
                },
            ),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            renderPreview(
                if (splitLayout) {
                    Modifier.height(if (hasPreview) availableHeight * effectiveSplit else 112.dp)
                } else if ((
                        expanded ||
                            showPointerControls
                        ) &&
                    (bounded || landscapeHeight != null && showPointerControls)
                ) {
                    Modifier.weight(1f)
                } else {
                    Modifier.height(
                        if (expanded ||
                            showPointerControls
                        ) {
                            240.dp
                        } else {
                            viewportHeight
                        },
                    )
                },
            )
            if (splitLayout && hasPreview) {
                val resizeDescription = stringResource(Res.string.companion_remote_pad_resize_cd)
                Box(
                    Modifier.fillMaxWidth().height(48.dp).pointerInput(containerHeightPx, maxSplit) {
                        detectVerticalDragGestures { change, amount ->
                            change.consume()
                            semanticSplit = (semanticSplit + amount / containerHeightPx.coerceAtLeast(1f)).coerceIn(0.2f, maxSplit)
                        }
                    }.clickable { moreMenuExpanded = true }.semantics {
                        contentDescription = resizeDescription
                    },
                ) {
                    Surface(
                        Modifier.align(Alignment.Center).size(width = 48.dp, height = 4.dp),
                        shape = RoundedCornerShape(4.dp),
                        color = colors.onSurface.copy(alpha = 0.24f),
                    ) {
                    }
                }
            }
            if (showPointerControls) {
                CompanionStreamControls(
                    mode = pointerMode, onMode = {
                        pointerMode = it
                        if (it == SunshinePointerMode.Touch) expanded = true
                    },
                    transform = viewportTransform, onTransform = { viewportTransform = it },
                    enabled = pointerEnabled, onInput = { sunshineController.sendInput(it) },
                    onChord = { sunshineController.sendInputs(it) },
                    onOmarchy = { pointerControls = false }, onOverview = onOverview,
                    modifier = Modifier.fillMaxWidth(), compact = true,
                )
                return@Column
            }

            Column(
                Modifier.fillMaxWidth().then(
                    if (bounded &&
                        !expanded &&
                        hasPreview
                    ) {
                        Modifier.weight(1f)
                    } else {
                        Modifier
                    },
                ).padding(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            ) {
                CompanionWindowCarousel(snapshot, enabled, invoke, onOverview = onOverview)
            }
            Surface(
                color = Color.Transparent,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    val switcherDescription = stringResource(Res.string.companion_remote_pad_switcher_cd)
                    Row(
                        Modifier.fillMaxWidth().pointerInput(workspaces.map { it.id }, enabled, snapshot.supported, snapshot.shortcuts) {
                            var distance = 0f
                            detectHorizontalDragGestures(
                                onDragStart = { distance = 0f },
                                onDragCancel = { distance = 0f },
                                onDragEnd = {
                                    // Clear before invoking: action callbacks may synchronously recompose or
                                    // cancel this pointer scope, and a completed fling must never leak into the next one.
                                    val committedDistance = distance / density
                                    distance = 0f
                                    companionWorkspaceFlingAction(latestSnapshot, latestEnabled, committedDistance)?.let(latestInvoke)
                                },
                                onHorizontalDrag = { change, amount ->
                                    if (companionWorkspaceGestureEnabled(latestSnapshot, latestEnabled)) {
                                        change.consume()
                                        distance += amount
                                    }
                                },
                            )
                        }.semantics {
                            contentDescription = switcherDescription
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val previousWorkspaceAction = companionWorkspaceSemanticAction(snapshot, enabled, next = false)
                        IconButton(
                            onClick = {
                                companionWorkspaceSemanticAction(latestSnapshot, latestEnabled, next = false)?.let(latestInvoke)
                            },
                            enabled = previousWorkspaceAction != null && workspaceIndex > 0,
                        ) {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.ChevronLeft,
                                stringResource(Res.string.companion_remote_pad_previous_workspace_cd),
                            )
                        }
                        if (workspaces.isEmpty()) {
                            Text(
                                stringResource(Res.string.companion_remote_pad_no_active_workspace),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                        } else {
                            val label = activeWorkspace?.let {
                                if (it.name == it.id.toString()) {
                                    stringResource(Res.string.companion_remote_pad_workspace, it.id)
                                } else {
                                    stringResource(Res.string.companion_remote_pad_workspace_named, it.id, it.name)
                                }
                            } ?: stringResource(Res.string.companion_remote_pad_no_active_workspace)
                            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    stringResource(Res.string.companion_remote_pad_swipe_or_choose),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                )
                            }
                        }
                        val nextWorkspaceAction = companionWorkspaceSemanticAction(snapshot, enabled, next = true)
                        IconButton(
                            onClick = {
                                companionWorkspaceSemanticAction(latestSnapshot, latestEnabled, next = true)?.let(latestInvoke)
                            },
                            enabled = nextWorkspaceAction != null && workspaceIndex >= 0 && workspaceIndex < workspaces.lastIndex,
                        ) {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Forward,
                                stringResource(Res.string.companion_remote_pad_next_workspace_cd),
                            )
                        }
                    }
                    if (workspaces.size > 1) {
                        val workspaceChoicesDescription = stringResource(Res.string.companion_remote_pad_workspace_choices_cd)
                        // Keep every host-reported workspace independently reachable.
                        // The row scrolls horizontally while the header above retains
                        // the one-action swipe gesture.
                        LazyRow(
                            modifier = Modifier.fillMaxWidth().semantics {
                                contentDescription = workspaceChoicesDescription
                            },
                            contentPadding = PaddingValues(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            items(workspaces, key = { it.id }) { item ->
                                val label = if (item.name == item.id.toString()) {
                                    stringResource(Res.string.companion_remote_pad_workspace, item.id)
                                } else {
                                    stringResource(Res.string.companion_remote_pad_workspace_named, item.id, item.name)
                                }
                                val itemDescription = if (item.active) {
                                    stringResource(Res.string.companion_remote_pad_current_workspace, label)
                                } else {
                                    stringResource(Res.string.companion_remote_pad_switch_to_workspace, label)
                                }
                                LuminaChip(
                                    selected = item.active,
                                    onClick = {
                                        companionWorkspaceTargetAction(latestSnapshot, latestEnabled, item.id)?.let(latestInvoke)
                                    },
                                    enabled = enabled && snapshot.supported && !item.active,
                                    label = label,
                                    modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).semantics {
                                        contentDescription = itemDescription
                                    },
                                )
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                OmarchyTextButton(onClick = onOverview, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Grid, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(Res.string.companion_remote_pad_windows))
                }
                IconButton(
                    onClick = { showKeyboard = true },
                    enabled = keyboardGate.enabled,
                    modifier = Modifier.semantics {
                        if (!keyboardGate.enabled) stateDescription = keyboardStateDescription
                    },
                ) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Keyboard,
                        stringResource(Res.string.companion_remote_pad_keyboard_cd),
                    )
                }
                if (live) {
                    IconButton(onClick = {
                        pointerControls = true
                    }) {
                        Icon(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Pointer,
                            stringResource(Res.string.companion_remote_pad_video_controls_cd),
                        )
                    }
                }
                Box {
                    OmarchyTextButton(onClick = { moreMenuExpanded = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(
                            com.lumina.ui.components.home.OmarchyHomeIcons.More,
                            stringResource(Res.string.companion_remote_pad_more_controls_cd),
                        )
                    }
                    OmarchyDropdownMenu(expanded = moreMenuExpanded, onDismissRequest = { moreMenuExpanded = false }) {
                        if (splitLayout && hasPreview) {
                            DropdownMenuItem(text = { Text(stringResource(Res.string.companion_remote_pad_more_controls)) }, onClick = {
                                semanticSplit = .33f
                                moreMenuExpanded = false
                            })
                            DropdownMenuItem(text = { Text(stringResource(Res.string.companion_remote_pad_balanced_preview)) }, onClick = {
                                semanticSplit = .5f
                                moreMenuExpanded = false
                            })
                            DropdownMenuItem(text = { Text(stringResource(Res.string.companion_remote_pad_more_preview)) }, onClick = {
                                semanticSplit = .67f
                                moreMenuExpanded = false
                            })
                            HorizontalDivider()
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(Res.string.companion_remote_pad_fullscreen)) },
                            enabled =
                            companionQuickAction(snapshot, enabled, "semantic:fullscreen") != null,
                            onClick = {
                                companionQuickAction(latestSnapshot, latestEnabled, "semantic:fullscreen")?.let(latestInvoke)
                                moreMenuExpanded =
                                    false
                            },
                        )
                        val floatAction = companionQuickAction(snapshot, enabled, "semantic:floating")
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(
                                        if (focused?.floating == true) {
                                            Res.string.companion_remote_pad_tile_window
                                        } else {
                                            Res.string.companion_remote_pad_float_window
                                        },
                                    ),
                                )
                            },
                            enabled = floatAction != null,
                            onClick = {
                                companionQuickAction(latestSnapshot, latestEnabled, "semantic:floating")?.let(latestInvoke)
                                moreMenuExpanded =
                                    false
                            },
                        )
                    }
                }
            }
        }
    }
}

internal fun companionRemoteDirection(x: Float, y: Float, threshold: Float): String? {
    if (!x.isFinite() || !y.isFinite() || !threshold.isFinite() || threshold <= 0 || maxOf(abs(x), abs(y)) < threshold) return null
    return if (abs(x) > abs(y)) {
        if (x < 0) "left" else "right"
    } else {
        if (y < 0) "up" else "down"
    }
}

internal fun companionRemoteAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    inApp: Boolean,
    key: String,
): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported) return null
    val directions = setOf("up", "down", "left", "right")
    if (!inApp) return key.takeIf { it in directions }?.let { DesktopCompanionAction("focus_$it") }
    if ("remote_navigation" !in snapshot.capabilities || key !in directions + setOf("enter", "escape", "tab", "backspace")) return null
    return DesktopCompanionAction("remote_key", key)
}

private const val WORKSPACE_NEXT_SEMANTIC_ID = "semantic:workspace_next"
private const val WORKSPACE_PREVIOUS_SEMANTIC_ID = "semantic:workspace_previous"

/** Workspace gestures are available only when the host advertised both input and the semantic action. */
internal fun companionWorkspaceGestureEnabled(snapshot: DesktopCompanionSnapshot, enabled: Boolean): Boolean = enabled &&
    snapshot.supported &&
    snapshot.shortcuts.any { it.id == WORKSPACE_NEXT_SEMANTIC_ID || it.id == WORKSPACE_PREVIOUS_SEMANTIC_ID }

/** Resolve the host-owned semantic action; never synthesize a compositor shortcut locally. */
internal fun companionWorkspaceSemanticAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    next: Boolean,
): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported) return null
    val id = if (next) WORKSPACE_NEXT_SEMANTIC_ID else WORKSPACE_PREVIOUS_SEMANTIC_ID
    return snapshot.shortcuts.firstOrNull { it.id == id }?.let { DesktopCompanionAction("shortcut", id) }
}

/** Direct workspace selection uses the host-validated workspace action. */
internal fun companionWorkspaceTargetAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    workspaceId: Int,
): DesktopCompanionAction? = if (enabled && snapshot.supported && workspaceId > 0) {
    DesktopCompanionAction("workspace", workspaceId.toString())
} else {
    null
}

/** Commit one adjacent semantic workspace action after an intentional horizontal fling. */
internal fun companionWorkspaceFlingAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    dragDistance: Float,
    thresholdPx: Float = 48f,
): DesktopCompanionAction? {
    if (!companionWorkspaceGestureEnabled(snapshot, enabled) ||
        !dragDistance.isFinite() ||
        !thresholdPx.isFinite() ||
        thresholdPx <= 0f ||
        abs(dragDistance) < thresholdPx
    ) {
        return null
    }
    val workspaces = snapshot.workspaces.distinctBy { it.id }.sortedBy { it.id }
    val activeIndex = workspaces.indexOfFirst { it.active }
    if (activeIndex < 0 || workspaces.size < 2) return null
    val next = dragDistance < 0f
    val destination = activeIndex + if (next) 1 else -1
    if (destination !in workspaces.indices) return null
    return companionWorkspaceSemanticAction(snapshot, enabled, next)
}
