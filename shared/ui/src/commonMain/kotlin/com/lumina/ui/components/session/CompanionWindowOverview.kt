package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import com.lumina.ui.text.uiText
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.stringResource

/** A geometry preview and discrete gestures; no screenshot or continuous input stream is implied. */
@Composable
internal fun CompanionWindowOverview(snapshot: DesktopCompanionSnapshot, enabled: Boolean, invoke: (DesktopCompanionAction) -> Unit) {
    val l10nReleaseOverAnotherTile = stringResource(Res.string.session_release_over_another_tile_to_reorder)
    val l10nReleaseInsideTheLayout = stringResource(Res.string.session_release_inside_the_layout_to_resize)
    val l10nReleaseInTheCenter = stringResource(Res.string.session_release_in_the_center_target_to)
    val l10nReleaseOverAWorkspace = stringResource(Res.string.session_release_over_a_workspace_to_move)
    val l10nViewOnly = stringResource(Res.string.common_view_only)
    val l10nTapToFocusHold = stringResource(Res.string.session_tap_to_focus_hold_a_tile)
    val l10nTapToFocusHold2 = stringResource(Res.string.session_tap_to_focus_hold_the_corner)
    val l10nTapToFocusHold3 = stringResource(Res.string.session_tap_to_focus_hold_a_tile_2)
    val l10nTapToFocusHold4 = stringResource(Res.string.session_tap_to_focus_hold_to_move)
    val l10nTapAWindowTo = stringResource(Res.string.session_tap_a_window_to_focus)
    val l10nMoveWindowToWorkspace = stringResource(Res.string.session_move_window_to_workspace)
    val l10nReleaseToMoveTo = stringResource(Res.string.session_release_to_move_to_workspace)
    val l10nMoveCancelledReleaseOver2 = stringResource(Res.string.session_move_cancelled_release_over_a_workspace_2)
    val l10nMoveKeepsYourCurrent = stringResource(Res.string.session_move_keeps_your_current_workspace_open)
    val l10nApplication = stringResource(Res.string.session_application)
    val l10nOfSwipeToSwitch = stringResource(Res.string.session_of_swipe_to_switch)
    val l10nDropOnAWorkspace = stringResource(Res.string.session_drop_on_a_workspace)
    val l10nHoldToMove = stringResource(Res.string.session_hold_to_move)
    val localizedWorkspaceLayoutTapAWindowToFocusInArrange =
        stringResource(Res.string.ui_workspace_layout_tap_a_window_to_focus_in_arrange__c06100)
    val localizedMoveFocusedWindowHoldAndDragToAWorkspaceO =
        stringResource(Res.string.ui_move_focused_window_hold_and_drag_to_a_workspace_o_2d80b8)
    val localizedDoneArranging = stringResource(Res.string.ui_done_arranging_a1016e)
    val localizedFocusPreviousWindow = stringResource(Res.string.ui_focus_previous_window_0c907d)
    val localizedFocusNextWindow = stringResource(Res.string.ui_focus_next_window_2f84cf)

    val active = snapshot.workspaces.firstOrNull { it.active } ?: return
    val windows = snapshot.windows.filter { it.workspaceId == active.id }.distinctBy { it.address }.sortedBy { it.address }
    if (windows.isEmpty()) {
        // The workspace exists; it just has nothing in it (RVW-S).
        Text(
            stringResource(Res.string.fine_workspace_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val focused = windows.firstOrNull { it.focused } ?: windows.first()
    val latestSnapshot by rememberUpdatedState(snapshot)
    val latestInvoke by rememberUpdatedState(invoke)
    val latestEnabled by rememberUpdatedState(enabled)
    val canMove = enabled && COMPANION_MOVE_WINDOW_CAPABILITY in snapshot.capabilities
    val canReorder = enabled && COMPANION_REORDER_WINDOW_CAPABILITY in snapshot.capabilities
    val canResize = enabled && COMPANION_RESIZE_WINDOW_CAPABILITY in snapshot.capabilities
    val canWindowState = enabled && COMPANION_WINDOW_STATE_CAPABILITY in snapshot.capabilities
    val destinations = snapshot.workspaces.filter { it.id > 0 && it.id != focused.workspaceId }.distinctBy { it.id }
    val arrangement = rememberCompanionArrangementState(active.id, canMove, canReorder)
    val destinationIds = destinations.map { it.id }
    val hovered = arrangement.hoveredWorkspace(destinationIds)
    val density = LocalDensity.current
    val swipeThreshold = with(density) { 48.dp.toPx() }
    val scheme = MaterialTheme.colorScheme
    val geometry = companionWindowLayout(windows)
    val textMeasurer = rememberTextMeasurer()
    val mapTextStyle = MaterialTheme.typography.bodySmall.copy(color = scheme.onSurface)

    fun focusStep(step: Int) {
        if (!latestEnabled) return
        companionWindowNeighbor(latestSnapshot, step)?.let { latestInvoke(DesktopCompanionAction("focus_window", it.address)) }
    }
    fun move(address: String, workspace: Int) {
        companionMoveAction(latestSnapshot, latestEnabled, address, workspace)?.let(latestInvoke)
    }

    fun applyGestureResult(result: CompanionWindowGestureResult) {
        when (result) {
            is CompanionWindowGestureResult.Commit -> {
                arrangement.gestureStatus = CompanionArrangementStatus(result.message)
                latestInvoke(result.action)
            }
            is CompanionWindowGestureResult.Cancel -> arrangement.gestureStatus = CompanionArrangementStatus(result.message)
            // A missing window target is a recoverable gesture; the rest are things this host can't do.
            is CompanionWindowGestureResult.Unavailable -> arrangement.gestureStatus = CompanionArrangementStatus(
                result.message,
                error = result.reason != CompanionWindowUnavailableReason.INVALID_WINDOW_TARGET,
            )
        }
    }

    val hasArrangementUi = destinations.isNotEmpty() || windows.size > 1 || geometry.isNotEmpty() || canWindowState

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (geometry.isNotEmpty()) {
            Canvas(
                Modifier.fillMaxWidth().height(192.dp).zIndex(
                    if (arrangement.draggingAddress !=
                        null
                    ) {
                        2f
                    } else {
                        0f
                    },
                ).onGloballyPositioned { arrangement.mapBounds = it.boundsInRoot() }
                    .pointerInput(geometry, enabled) {
                        detectTapGestures { position ->
                            if (latestEnabled) {
                                companionWindowAt(geometry, size.width.toFloat(), size.height.toFloat(), position, 8.dp.toPx())?.let {
                                    latestInvoke(DesktopCompanionAction("focus_window", it))
                                }
                            }
                        }
                    }
                    .pointerInput(geometry, arrangement.arrangementMode, canMove, canReorder, canResize, canWindowState, destinationIds) {
                        if (!canMove && !canReorder && !canResize && !canWindowState) return@pointerInput
                        try {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { position ->
                                    val handle = 18.dp.toPx()
                                    val address = when (arrangement.arrangementMode) {
                                        COMPANION_ARRANGEMENT_MODE_RESIZE -> companionWindowResizeHandleAt(
                                            geometry,
                                            size.width.toFloat(),
                                            size.height.toFloat(),
                                            position,
                                            8.dp.toPx(),
                                            handle,
                                        )
                                        else -> companionWindowAt(
                                            geometry,
                                            size.width.toFloat(),
                                            size.height.toFloat(),
                                            position,
                                            8.dp.toPx(),
                                        )
                                    }
                                    arrangement.draggingAddress = address
                                    if (arrangement.draggingAddress != null) {
                                        arrangement.moveCancelled = false
                                        arrangement.draggingMode = arrangement.arrangementMode
                                        arrangement.gestureStatus = null
                                        arrangement.arranging = true
                                        arrangement.dragStart = arrangement.mapBounds.topLeft + position
                                        arrangement.dragPoint = arrangement.dragStart
                                    }
                                },
                                onDragCancel = {
                                    if (arrangement.draggingAddress != null) arrangement.moveCancelled = true
                                    arrangement.draggingAddress = null
                                    arrangement.draggingMode = null
                                    arrangement.gestureStatus = CompanionArrangementStatus(
                                        uiText(Res.string.session_gesture_cancelled_no_desktop_change_was),
                                    )
                                },
                                onDragEnd = {
                                    val address = arrangement.draggingAddress
                                    val mode = arrangement.draggingMode
                                    val target =
                                        companionWindowDropTarget(
                                            arrangement.dragPoint,
                                            arrangement.dropBounds,
                                            destinationIds,
                                            arrangement.destinationBounds,
                                        )
                                    arrangement.draggingAddress = null
                                    arrangement.draggingMode = null
                                    if (address != null) {
                                        when (mode) {
                                            COMPANION_ARRANGEMENT_MODE_REORDER -> {
                                                val local = arrangement.dragPoint - arrangement.mapBounds.topLeft
                                                val targetAddress = companionWindowAt(
                                                    geometry,
                                                    arrangement.mapBounds.width,
                                                    arrangement.mapBounds.height,
                                                    local,
                                                    8.dp.toPx(),
                                                )
                                                val placement = companionWindowReorderPlacement(
                                                    geometry,
                                                    arrangement.mapBounds.width,
                                                    arrangement.mapBounds.height,
                                                    local,
                                                    targetAddress,
                                                    8.dp.toPx(),
                                                ) ?: CompanionWindowReorderPlacement.AFTER
                                                applyGestureResult(
                                                    companionWindowReorderGesture(
                                                        latestSnapshot,
                                                        latestEnabled,
                                                        address,
                                                        targetAddress,
                                                        placement,
                                                    ),
                                                )
                                            }
                                            COMPANION_ARRANGEMENT_MODE_RESIZE -> {
                                                val window = latestSnapshot.windows.firstOrNull { it.address == address }
                                                val dimensions = companionWindowResizeDimensions(
                                                    latestSnapshot.windows,
                                                    address,
                                                    arrangement.dragPoint - arrangement.dragStart,
                                                    arrangement.mapBounds.width,
                                                    arrangement.mapBounds.height,
                                                    8.dp.toPx(),
                                                )
                                                applyGestureResult(
                                                    companionWindowResizeGesture(
                                                        latestSnapshot,
                                                        latestEnabled,
                                                        address,
                                                        CompanionWindowResizeEdge.BOTTOM_RIGHT,
                                                        dimensions?.first ?: window?.width ?: 0,
                                                        dimensions?.second ?: window?.height ?: 0,
                                                        arrangement.mapBounds.contains(arrangement.dragPoint),
                                                    ),
                                                )
                                            }
                                            COMPANION_ARRANGEMENT_MODE_FULLSCREEN -> {
                                                val local = arrangement.dragPoint - arrangement.mapBounds.topLeft
                                                applyGestureResult(
                                                    companionWindowFullscreenGesture(
                                                        latestSnapshot,
                                                        latestEnabled,
                                                        address,
                                                        companionWindowCenterDropContains(
                                                            arrangement.mapBounds.width,
                                                            arrangement.mapBounds.height,
                                                            local,
                                                        ),
                                                    ),
                                                )
                                            }
                                            else -> if (target != null) {
                                                move(address, target)
                                            } else {
                                                arrangement.moveCancelled = true
                                                arrangement.gestureStatus = CompanionArrangementStatus(
                                                    uiText(Res.string.session_move_cancelled_release_over_a_workspace),
                                                )
                                            }
                                        }
                                    }
                                },
                                onDrag = { change, amount ->
                                    if (arrangement.draggingAddress != null) {
                                        change.consume()
                                        arrangement.dragPoint += amount
                                    }
                                },
                            )
                        } finally {
                            arrangement.draggingAddress = null
                            arrangement.draggingMode = null
                        }
                    }.semantics {
                        contentDescription =
                            localizedWorkspaceLayoutTapAWindowToFocusInArrange
                    },
            ) {
                val inset = 8.dp.toPx()
                val extentX = geometry.maxOf { it.left + it.width }
                val extentY = geometry.maxOf { it.top + it.height }
                val scale = minOf((size.width - inset * 2) / extentX, (size.height - inset * 2) / extentY)
                val origin = Offset((size.width - extentX * scale) / 2, (size.height - extentY * scale) / 2)
                geometry.forEach { tile ->
                    val dragOffset =
                        if (tile.address == arrangement.draggingAddress) arrangement.dragPoint - arrangement.dragStart else Offset.Zero
                    val x = origin.x + tile.left * scale + dragOffset.x
                    val y = origin.y + tile.top * scale + dragOffset.y
                    val tileSize = Size(tile.width * scale, tile.height * scale)
                    drawRoundRect(
                        if (tile.address ==
                            focused.address
                        ) {
                            scheme.primary.copy(alpha = 0.15f)
                        } else {
                            scheme.onSurface.copy(alpha = 0.04f)
                        },
                        Offset(x, y),
                        tileSize,
                        cornerRadius = CornerRadius(8.dp.toPx()),
                    )
                    drawRoundRect(
                        if (tile.address ==
                            focused.address
                        ) {
                            scheme.primary
                        } else {
                            scheme.outline
                        },
                        Offset(x, y),
                        tileSize,
                        cornerRadius = CornerRadius(8.dp.toPx()),
                        style = Stroke(
                            if (tile.address == arrangement.draggingAddress ||
                                tile.address == focused.address
                            ) {
                                2.dp.toPx()
                            } else {
                                1.dp.toPx()
                            },
                        ),
                    )
                    if (tileSize.width > 40.dp.toPx() && tileSize.height > 24.dp.toPx()) {
                        val window = windows.firstOrNull { it.address == tile.address }
                        val label = window?.app.orEmpty()
                        clipRect(x + 4.dp.toPx(), y, x + tileSize.width - 4.dp.toPx(), y + tileSize.height) {
                            drawText(
                                textMeasurer,
                                label,
                                Offset(x + 6.dp.toPx(), y + 6.dp.toPx()),
                                style = mapTextStyle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                size = Size(
                                    tileSize.width - 12.dp.toPx(),
                                    tileSize.height - 12.dp.toPx(),
                                ),
                            )
                        }
                    }
                    if (arrangement.arranging &&
                        arrangement.arrangementMode == COMPANION_ARRANGEMENT_MODE_RESIZE &&
                        canResize &&
                        tile.address == focused.address
                    ) {
                        val handleSize = 14.dp.toPx()
                        drawRoundRect(
                            color = scheme.primary,
                            topLeft = Offset(x + tileSize.width - handleSize, y + tileSize.height - handleSize),
                            size = Size(handleSize, handleSize),
                            cornerRadius = CornerRadius(2.dp.toPx()),
                        )
                    }
                }
                if (arrangement.arranging && arrangement.arrangementMode == COMPANION_ARRANGEMENT_MODE_FULLSCREEN && canWindowState) {
                    val centerWidth = size.width * 0.34f
                    val centerHeight = size.height * 0.34f
                    drawRoundRect(
                        color = scheme.primary.copy(alpha = if (arrangement.draggingAddress != null) 0.18f else 0.08f),
                        topLeft = Offset((size.width - centerWidth) / 2f, (size.height - centerHeight) / 2f),
                        size = Size(centerWidth, centerHeight),
                        cornerRadius = CornerRadius(12.dp.toPx()),
                    )
                    drawRoundRect(
                        color = scheme.primary.copy(alpha = 0.8f),
                        topLeft = Offset((size.width - centerWidth) / 2f, (size.height - centerHeight) / 2f),
                        size = Size(centerWidth, centerHeight),
                        cornerRadius = CornerRadius(12.dp.toPx()),
                        style = Stroke(2.dp.toPx()),
                    )
                }
            }
            Text(
                when {
                    arrangement.draggingAddress != null &&
                        arrangement.draggingMode == COMPANION_ARRANGEMENT_MODE_REORDER ->
                        l10nReleaseOverAnotherTile
                    arrangement.draggingAddress != null &&
                        arrangement.draggingMode == COMPANION_ARRANGEMENT_MODE_RESIZE ->
                        l10nReleaseInsideTheLayout
                    arrangement.draggingAddress != null &&
                        arrangement.draggingMode == COMPANION_ARRANGEMENT_MODE_FULLSCREEN ->
                        l10nReleaseInTheCenter
                    arrangement.draggingAddress != null -> l10nReleaseOverAWorkspace
                    !enabled -> l10nViewOnly
                    arrangement.arrangementMode == COMPANION_ARRANGEMENT_MODE_REORDER &&
                        canReorder ->
                        l10nTapToFocusHold
                    arrangement.arrangementMode == COMPANION_ARRANGEMENT_MODE_RESIZE &&
                        canResize ->
                        l10nTapToFocusHold2
                    arrangement.arrangementMode == COMPANION_ARRANGEMENT_MODE_FULLSCREEN && canWindowState ->
                        l10nTapToFocusHold3
                    canMove -> l10nTapToFocusHold4
                    else -> l10nTapAWindowTo
                },
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
            Text(
                stringResource(Res.string.ui_focused_window_9dfc03),
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )
        }
        if (arrangement.arranging) {
            HorizontalDivider(color = scheme.outlineVariant)
            CompanionArrangeControls(
                arrangement = arrangement,
                windows = windows,
                destinations = destinations,
                geometry = geometry,
                focused = focused,
                canReorder = canReorder,
                canResize = canResize,
                canWindowState = canWindowState,
                latestSnapshot = latestSnapshot,
                latestEnabled = latestEnabled,
                latestInvoke = latestInvoke,
                applyGestureResult = ::applyGestureResult,
            )
        }
        if (arrangement.arranging &&
            arrangement.arrangementMode == COMPANION_ARRANGEMENT_MODE_WORKSPACE_MOVE &&
            COMPANION_MOVE_WINDOW_CAPABILITY in snapshot.capabilities &&
            destinations.isNotEmpty()
        ) {
            LazyRow(
                modifier = Modifier.onGloballyPositioned {
                    arrangement.dropBounds = it.boundsInRoot()
                },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(destinations, key = { it.id }) { workspace ->
                    DisposableEffect(workspace.id) { onDispose { arrangement.destinationBounds.remove(workspace.id) } }
                    Surface(
                        modifier = Modifier.onGloballyPositioned { arrangement.destinationBounds[workspace.id] = it.boundsInRoot() },
                        color = if (arrangement.draggingAddress != null && hovered == workspace.id) scheme.primary else scheme.surface,
                        contentColor =
                        if (arrangement.draggingAddress != null && hovered == workspace.id) scheme.onPrimary else scheme.onSurface,
                        shape = LuminaCorners.Pane,
                        border = BorderStroke(1.dp, if (arrangement.draggingAddress != null) scheme.primary else scheme.outlineVariant),
                    ) {
                        Box(
                            Modifier.heightIn(min = 56.dp).widthIn(min = 72.dp).padding(horizontal = 12.dp).semantics {
                                contentDescription = l10nMoveWindowToWorkspace.fill(workspace.id, workspace.name)
                            },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("→ ${workspace.id}", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
            Text(
                if (arrangement.draggingAddress != null &&
                    hovered != null
                ) {
                    l10nReleaseToMoveTo.fill(hovered)
                } else if (arrangement.moveCancelled) {
                    l10nMoveCancelledReleaseOver2
                } else {
                    l10nMoveKeepsYourCurrent
                },
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )
        }
        Surface(
            modifier = Modifier.zIndex(
                if (arrangement.draggingAddress !=
                    null
                ) {
                    1f
                } else {
                    0f
                },
            ),
            shape = LuminaCorners.Pane,
            border = BorderStroke(1.dp, scheme.outlineVariant),
            color = scheme.onSurface.copy(alpha = 0.035f),
        ) {
            Column {
                Row(
                    Modifier.fillMaxWidth().pointerInput(active.id, windows.map { it.address }, focused.address, enabled) {
                        var distance = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { distance = 0f },
                            onDragCancel = { distance = 0f },
                            onDragEnd = {
                                if (kotlin.math.abs(distance) >= swipeThreshold) focusStep(if (distance < 0) 1 else -1)
                                distance = 0f
                            },
                            onHorizontalDrag = { change, amount ->
                                if (latestEnabled) {
                                    change.consume()
                                    distance += amount
                                }
                            },
                        )
                    }.padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { focusStep(-1) }, enabled = enabled && windows.size > 1) {
                        Icon(com.lumina.ui.components.home.OmarchyHomeIcons.ChevronLeft, localizedFocusPreviousWindow)
                    }
                    Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                        Text(focused.app.ifBlank { l10nApplication }, style = MaterialTheme.typography.labelSmall, color = scheme.primary)
                        Text(
                            focused.title.ifBlank {
                                windowAppName(focused.app)
                            },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            l10nOfSwipeToSwitch.fill(windows.indexOf(focused) + 1, windows.size),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { focusStep(1) }, enabled = enabled && windows.size > 1) {
                        Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Forward, localizedFocusNextWindow)
                    }
                }
                if (arrangement.arranging && COMPANION_MOVE_WINDOW_CAPABILITY in snapshot.capabilities) {
                    HorizontalDivider(color = scheme.outlineVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            Modifier.weight(1f).heightIn(min = 48.dp).drawWithContent {
                                // Move the drawing, not the gesture's coordinate system.
                                val delta =
                                    if (arrangement.draggingAddress != null) arrangement.dragPoint - arrangement.dragStart else Offset.Zero
                                translate(delta.x, delta.y) { this@drawWithContent.drawContent() }
                            }.background(scheme.surface).onGloballyPositioned { arrangement.handleBounds = it.boundsInRoot() }
                                .pointerInput(focused.address, canMove, destinationIds) {
                                    if (!canMove || destinations.isEmpty()) return@pointerInput
                                    try {
                                        detectDragGesturesAfterLongPress(
                                            onDragStart = { offset ->
                                                arrangement.moveCancelled = false
                                                arrangement.draggingAddress = focused.address
                                                arrangement.dragStart = arrangement.handleBounds.topLeft + offset
                                                arrangement.dragPoint = arrangement.dragStart
                                            },
                                            onDragCancel = {
                                                if (arrangement.draggingAddress != null) arrangement.moveCancelled = true
                                                arrangement.draggingAddress = null
                                            },
                                            onDragEnd = {
                                                val address = arrangement.draggingAddress
                                                val target =
                                                    companionWindowDropTarget(
                                                        arrangement.dragPoint,
                                                        arrangement.dropBounds,
                                                        destinationIds,
                                                        arrangement.destinationBounds,
                                                    )
                                                arrangement.draggingAddress = null
                                                if (address != null &&
                                                    target != null
                                                ) {
                                                    move(address, target)
                                                } else if (address != null) {
                                                    arrangement.moveCancelled = true
                                                }
                                            },
                                            onDrag = { change, delta ->
                                                change.consume()
                                                arrangement.dragPoint += delta
                                            },
                                        )
                                    } finally {
                                        arrangement.draggingAddress = null
                                    }
                                }.padding(horizontal = 12.dp).semantics {
                                    contentDescription = localizedMoveFocusedWindowHoldAndDragToAWorkspaceO
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Drag,
                                null,
                                Modifier.size(LuminaIconSize.Medium),
                                tint = scheme.primary,
                            )
                            Text(
                                if (arrangement.draggingAddress !=
                                    null
                                ) {
                                    l10nDropOnAWorkspace
                                } else {
                                    l10nHoldToMove
                                },
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        Box {
                            OmarchyTextButton(onClick = {
                                arrangement.moveMenu = true
                            }, enabled = canMove && destinations.isNotEmpty(), shape = RectangleShape) {
                                Text(stringResource(Res.string.ui_move_cd799d))
                            }
                            OmarchyDropdownMenu(
                                expanded = arrangement.moveMenu && canMove,
                                onDismissRequest = { arrangement.moveMenu = false },
                            ) {
                                destinations.forEach { workspace ->
                                    OmarchyDropdownMenuItem(
                                        text = { Text(stringResource(Res.string.sui_workspace_number_name, workspace.id, workspace.name)) },
                                        onClick = {
                                            arrangement.moveMenu = false
                                            move(focused.address, workspace.id)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!arrangement.arranging && hasArrangementUi) {
            OmarchyTextButton(onClick = {
                arrangement.arranging = true
                arrangement.gestureStatus = null
            }, enabled = true, shape = LuminaCorners.Pane) {
                Text(stringResource(Res.string.ui_edit_layout_e73b0a))
            }
        }
    }
}
