package com.luminaflex.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.engine.protocol.DesktopCompanionWindow
import com.luminaflex.ui.components.OmarchyDropdownMenu
import com.luminaflex.ui.components.OmarchyTextButton

/** A geometry preview and discrete gestures; no screenshot or continuous input stream is implied. */
@Composable
internal fun CompanionWindowOverview(snapshot: DesktopCompanionSnapshot, enabled: Boolean, invoke: (DesktopCompanionAction) -> Unit) {
    val active = snapshot.workspaces.firstOrNull { it.active } ?: return
    val windows = snapshot.windows.filter { it.workspaceId == active.id }.distinctBy { it.address }.sortedBy { it.address }
    if (windows.isEmpty()) return
    val focused = windows.firstOrNull { it.focused } ?: windows.first()
    val latestSnapshot by rememberUpdatedState(snapshot)
    val latestInvoke by rememberUpdatedState(invoke)
    val latestEnabled by rememberUpdatedState(enabled)
    val canMove = enabled && "move_window_to_workspace" in snapshot.capabilities
    val canReorder = enabled && COMPANION_REORDER_WINDOW_CAPABILITY in snapshot.capabilities
    val canResize = enabled && COMPANION_RESIZE_WINDOW_CAPABILITY in snapshot.capabilities
    val canWindowState = enabled && "window_state" in snapshot.capabilities
    val destinations = snapshot.workspaces.filter { it.id > 0 && it.id != focused.workspaceId }.distinctBy { it.id }
    var moveMenu by remember { mutableStateOf(false) }
    var arranging by rememberSaveable(active.id) { mutableStateOf(false) }
    var arrangementMode by rememberSaveable(active.id) {
        mutableStateOf(
            when {
                canMove -> "workspace_move"
                canReorder -> "reorder"
                else -> "resize"
            },
        )
    }
    var draggingAddress by remember { mutableStateOf<String?>(null) }
    var draggingMode by remember { mutableStateOf<String?>(null) }
    var dragPoint by remember { mutableStateOf(Offset.Zero) }
    var dragStart by remember { mutableStateOf(Offset.Zero) }
    var moveCancelled by remember { mutableStateOf(false) }
    var gestureStatus by remember { mutableStateOf<String?>(null) }
    var mapBounds by remember { mutableStateOf(Rect.Zero) }
    var handleBounds by remember { mutableStateOf(Rect.Zero) }
    var dropBounds by remember { mutableStateOf(Rect.Zero) }
    val destinationBounds = remember { mutableStateMapOf<Int, Rect>() }
    val destinationIds = destinations.map { it.id }
    val hovered = if (dropBounds.contains(dragPoint)) {
        destinationIds.firstOrNull {
            destinationBounds[it]?.contains(dragPoint) == true
        }
    } else {
        null
    }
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
                gestureStatus = result.message
                latestInvoke(result.action)
            }
            is CompanionWindowGestureResult.Cancel -> gestureStatus = result.message
            is CompanionWindowGestureResult.Unavailable -> gestureStatus = result.message
        }
    }

    val hasArrangementUi = destinations.isNotEmpty() || windows.size > 1 || geometry.isNotEmpty() || canWindowState

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (geometry.isNotEmpty()) {
            Canvas(
                Modifier.fillMaxWidth().height(192.dp).zIndex(
                    if (draggingAddress !=
                        null
                    ) {
                        2f
                    } else {
                        0f
                    },
                ).onGloballyPositioned { mapBounds = it.boundsInRoot() }
                    .pointerInput(geometry, enabled) {
                        detectTapGestures { position ->
                            if (latestEnabled) {
                                companionWindowAt(geometry, size.width.toFloat(), size.height.toFloat(), position, 8.dp.toPx())?.let {
                                    latestInvoke(DesktopCompanionAction("focus_window", it))
                                }
                            }
                        }
                    }
                    .pointerInput(geometry, arrangementMode, canMove, canReorder, canResize, canWindowState, destinationIds) {
                        if (!canMove && !canReorder && !canResize && !canWindowState) return@pointerInput
                        try {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { position ->
                                    val handle = 18.dp.toPx()
                                    val address = when (arrangementMode) {
                                        "resize" -> companionWindowResizeHandleAt(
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
                                    draggingAddress = address
                                    if (draggingAddress != null) {
                                        moveCancelled = false
                                        draggingMode = arrangementMode
                                        gestureStatus = null
                                        arranging = true
                                        dragStart = mapBounds.topLeft + position
                                        dragPoint = dragStart
                                    }
                                },
                                onDragCancel = {
                                    if (draggingAddress != null) moveCancelled = true
                                    draggingAddress = null
                                    draggingMode = null
                                    gestureStatus = "Gesture cancelled; no desktop change was sent."
                                },
                                onDragEnd = {
                                    val address = draggingAddress
                                    val mode = draggingMode
                                    val target = companionWindowDropTarget(dragPoint, dropBounds, destinationIds, destinationBounds)
                                    draggingAddress = null
                                    draggingMode = null
                                    if (address != null) {
                                        when (mode) {
                                            "reorder" -> {
                                                val local = dragPoint - mapBounds.topLeft
                                                val targetAddress = companionWindowAt(
                                                    geometry,
                                                    mapBounds.width,
                                                    mapBounds.height,
                                                    local,
                                                    8.dp.toPx(),
                                                )
                                                val placement = companionWindowReorderPlacement(
                                                    geometry,
                                                    mapBounds.width,
                                                    mapBounds.height,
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
                                            "resize" -> {
                                                val window = latestSnapshot.windows.firstOrNull { it.address == address }
                                                val dimensions = companionWindowResizeDimensions(
                                                    latestSnapshot.windows,
                                                    address,
                                                    dragPoint - dragStart,
                                                    mapBounds.width,
                                                    mapBounds.height,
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
                                                        mapBounds.contains(dragPoint),
                                                    ),
                                                )
                                            }
                                            "fullscreen" -> {
                                                val local = dragPoint - mapBounds.topLeft
                                                applyGestureResult(
                                                    companionWindowFullscreenGesture(
                                                        latestSnapshot,
                                                        latestEnabled,
                                                        address,
                                                        companionWindowCenterDropContains(
                                                            mapBounds.width,
                                                            mapBounds.height,
                                                            local,
                                                        ),
                                                    ),
                                                )
                                            }
                                            else -> if (target != null) {
                                                move(address, target)
                                            } else {
                                                moveCancelled = true
                                                gestureStatus = "Move cancelled; release over a workspace to commit."
                                            }
                                        }
                                    }
                                },
                                onDrag = { change, amount ->
                                    if (draggingAddress != null) {
                                        change.consume()
                                        dragPoint += amount
                                    }
                                },
                            )
                        } finally {
                            draggingAddress = null
                            draggingMode = null
                        }
                    }.semantics {
                        contentDescription =
                            "Workspace layout. Tap a window to focus. In arrange mode, hold a tile and release on a measured target to commit; release outside to cancel."
                    },
            ) {
                val inset = 8.dp.toPx()
                val extentX = geometry.maxOf { it.left + it.width }
                val extentY = geometry.maxOf { it.top + it.height }
                val scale = minOf((size.width - inset * 2) / extentX, (size.height - inset * 2) / extentY)
                val origin = Offset((size.width - extentX * scale) / 2, (size.height - extentY * scale) / 2)
                geometry.forEach { tile ->
                    val dragOffset = if (tile.address == draggingAddress) dragPoint - dragStart else Offset.Zero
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
                            if (tile.address == draggingAddress ||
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
                    if (arranging && arrangementMode == "resize" && canResize && tile.address == focused.address) {
                        val handleSize = 14.dp.toPx()
                        drawRoundRect(
                            color = scheme.primary,
                            topLeft = Offset(x + tileSize.width - handleSize, y + tileSize.height - handleSize),
                            size = Size(handleSize, handleSize),
                            cornerRadius = CornerRadius(2.dp.toPx()),
                        )
                    }
                }
                if (arranging && arrangementMode == "fullscreen" && canWindowState) {
                    val centerWidth = size.width * 0.34f
                    val centerHeight = size.height * 0.34f
                    drawRoundRect(
                        color = scheme.primary.copy(alpha = if (draggingAddress != null) 0.18f else 0.08f),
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
                    draggingAddress != null && draggingMode == "reorder" -> "Release over another tile to reorder; outside cancels"
                    draggingAddress != null && draggingMode == "resize" -> "Release inside the layout to resize; outside cancels"
                    draggingAddress != null && draggingMode == "fullscreen" -> "Release in the center target to fullscreen; outside cancels"
                    draggingAddress != null -> "Release over a workspace to move"
                    !enabled -> "View only"
                    arrangementMode == "reorder" && canReorder -> "Tap to focus · hold a tile to reorder"
                    arrangementMode == "resize" && canResize -> "Tap to focus · hold the corner handle to resize"
                    arrangementMode == "fullscreen" && canWindowState ->
                        "Tap to focus · hold a tile and drop it in the center to fullscreen"
                    canMove -> "Tap to focus · hold to move"
                    else -> "Tap a window to focus"
                },
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
            Text("Window layout", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        }
        if (arranging) {
            HorizontalDivider(color = scheme.outlineVariant)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Arrange focused window", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "Drag is optional; buttons below perform the same committed operation.",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = {
                        arranging = false
                        draggingAddress = null
                        draggingMode = null
                    }) {
                        Icon(Icons.Rounded.Close, "Done arranging")
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OmarchyTextButton(
                        onClick = {
                            arrangementMode = "workspace_move"
                            gestureStatus = null
                        },
                        enabled = destinations.isNotEmpty(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Workspace") }
                    OmarchyTextButton(
                        onClick = {
                            arrangementMode = "reorder"
                            gestureStatus = null
                        },
                        enabled = windows.size > 1,
                        modifier = Modifier.heightIn(min = 48.dp).semantics {
                            if (!canReorder) stateDescription = "Unavailable: host tile reorder dispatch is not advertised."
                        },
                    ) { Text("Reorder tiles") }
                    OmarchyTextButton(
                        onClick = {
                            arrangementMode = "resize"
                            gestureStatus = null
                        },
                        enabled = geometry.isNotEmpty(),
                        modifier = Modifier.heightIn(min = 48.dp).semantics {
                            if (!canResize) stateDescription = "Unavailable: host tile resize dispatch is not advertised."
                        },
                    ) { Text("Resize tile") }
                    OmarchyTextButton(
                        onClick = {
                            arrangementMode = "fullscreen"
                            gestureStatus = null
                        },
                        enabled = windows.isNotEmpty(),
                        modifier = Modifier.heightIn(min = 48.dp).semantics {
                            if (!canWindowState) stateDescription = "Unavailable: host window state dispatch is not advertised."
                        },
                    ) { Text("Fullscreen drop") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OmarchyTextButton(
                        onClick = {
                            companionWindowStateAction(latestSnapshot, latestEnabled, "fullscreen_window", focused.address)
                                ?.let {
                                    gestureStatus = "Fullscreen toggle committed for ${focused.app.ifBlank { "window" }}."
                                    latestInvoke(it)
                                }
                        },
                        enabled = canWindowState,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                            if (!canWindowState) stateDescription = "Unavailable: host window state dispatch is not advertised."
                        },
                    ) { Text("Fullscreen") }
                    OmarchyTextButton(
                        onClick = {
                            companionWindowStateAction(latestSnapshot, latestEnabled, "floating_window", focused.address)
                                ?.let {
                                    gestureStatus = "Float/tile toggle committed for ${focused.app.ifBlank { "window" }}."
                                    latestInvoke(it)
                                }
                        },
                        enabled = canWindowState,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                            if (!canWindowState) stateDescription = "Unavailable: host window state dispatch is not advertised."
                        },
                    ) { Text("Float / tile") }
                }
                when (arrangementMode) {
                    "reorder" -> {
                        Text(
                            if (canReorder) {
                                "Hold the focused tile and release over another tile, or choose a destination."
                            } else {
                                "Tile reorder unavailable: this host has no validated Hyprland dispatcher; no keyboard chord was guessed."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (canReorder) scheme.onSurfaceVariant else scheme.error,
                            modifier = Modifier.semantics {
                                if (!canReorder) stateDescription = "Unavailable: host tile reorder dispatch is not advertised."
                            },
                        )
                        windows.filter { it.address != focused.address }.forEach { targetWindow ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    targetWindow.app.ifBlank { targetWindow.title.ifBlank { "Window" } },
                                    Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                OmarchyTextButton(
                                    onClick = {
                                        applyGestureResult(
                                            companionWindowReorderGesture(
                                                latestSnapshot,
                                                latestEnabled,
                                                focused.address,
                                                targetWindow.address,
                                                CompanionWindowReorderPlacement.BEFORE,
                                            ),
                                        )
                                    },
                                    enabled = canReorder,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("Before") }
                                OmarchyTextButton(
                                    onClick = {
                                        applyGestureResult(
                                            companionWindowReorderGesture(
                                                latestSnapshot,
                                                latestEnabled,
                                                focused.address,
                                                targetWindow.address,
                                                CompanionWindowReorderPlacement.AFTER,
                                            ),
                                        )
                                    },
                                    enabled = canReorder,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("After") }
                            }
                        }
                    }
                    "resize" -> {
                        Text(
                            if (canResize) {
                                "Hold the focused tile’s corner handle and release inside the layout, or use a size button."
                            } else {
                                "Tile resize unavailable: this host has no validated Hyprland dispatcher; no keyboard chord was guessed."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (canResize) scheme.onSurfaceVariant else scheme.error,
                            modifier = Modifier.semantics {
                                if (!canResize) stateDescription = "Unavailable: host tile resize dispatch is not advertised."
                            },
                        )
                        val currentWidth = focused.width ?: 0
                        val currentHeight = focused.height ?: 0
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(
                                "Wider" to (currentWidth + 80 to currentHeight),
                                "Narrower" to ((currentWidth - 80).coerceAtLeast(1) to currentHeight),
                                "Taller" to (currentWidth to currentHeight + 80),
                                "Shorter" to (currentWidth to (currentHeight - 80).coerceAtLeast(1)),
                            ).forEach { (label, dimensions) ->
                                OmarchyTextButton(
                                    onClick = {
                                        applyGestureResult(
                                            companionWindowResizeGesture(
                                                latestSnapshot,
                                                latestEnabled,
                                                focused.address,
                                                CompanionWindowResizeEdge.BOTTOM_RIGHT,
                                                dimensions.first,
                                                dimensions.second,
                                            ),
                                        )
                                    },
                                    enabled = canResize,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                ) { Text(label, maxLines = 1) }
                            }
                        }
                    }
                }
                gestureStatus?.let { status ->
                    Text(
                        status,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (status.contains("unavailable", ignoreCase = true) ||
                            status.contains("no validated", ignoreCase = true)
                        ) {
                            scheme.error
                        } else {
                            scheme.onSurfaceVariant
                        },
                        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
        if (arranging &&
            arrangementMode == "workspace_move" &&
            "move_window_to_workspace" in snapshot.capabilities &&
            destinations.isNotEmpty()
        ) {
            LazyRow(
                modifier = Modifier.onGloballyPositioned {
                    dropBounds = it.boundsInRoot()
                },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(destinations, key = { it.id }) { workspace ->
                    DisposableEffect(workspace.id) { onDispose { destinationBounds.remove(workspace.id) } }
                    Surface(
                        modifier = Modifier.onGloballyPositioned { destinationBounds[workspace.id] = it.boundsInRoot() },
                        color = if (draggingAddress != null && hovered == workspace.id) scheme.primary else scheme.surface,
                        contentColor = if (draggingAddress != null && hovered == workspace.id) scheme.onPrimary else scheme.onSurface,
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, if (draggingAddress != null) scheme.primary else scheme.outlineVariant),
                    ) {
                        Box(
                            Modifier.heightIn(min = 56.dp).widthIn(min = 72.dp).padding(horizontal = 12.dp).semantics {
                                contentDescription = "Move window to workspace ${workspace.id}, ${workspace.name}"
                            },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("→ ${workspace.id}", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
            Text(
                if (draggingAddress != null &&
                    hovered != null
                ) {
                    "Release to move to workspace $hovered"
                } else if (moveCancelled) {
                    "Move cancelled · release over a workspace to commit"
                } else {
                    "Move keeps your current workspace open"
                },
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )
        }
        Surface(
            modifier = Modifier.zIndex(
                if (draggingAddress !=
                    null
                ) {
                    1f
                } else {
                    0f
                },
            ),
            shape = RoundedCornerShape(8.dp),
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
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "Focus previous window")
                    }
                    Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                        Text(focused.app.ifBlank { "Application" }, style = MaterialTheme.typography.labelSmall, color = scheme.primary)
                        Text(
                            focused.title.ifBlank {
                                focused.app
                            },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${windows.indexOf(focused) + 1} of ${windows.size} · swipe to switch",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { focusStep(1) }, enabled = enabled && windows.size > 1) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Focus next window")
                    }
                }
                if (arranging && "move_window_to_workspace" in snapshot.capabilities) {
                    HorizontalDivider(color = scheme.outlineVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            Modifier.weight(1f).heightIn(min = 48.dp).drawWithContent {
                                // Move the drawing, not the gesture's coordinate system.
                                val delta = if (draggingAddress != null) dragPoint - dragStart else Offset.Zero
                                translate(delta.x, delta.y) { this@drawWithContent.drawContent() }
                            }.background(scheme.surface).onGloballyPositioned { handleBounds = it.boundsInRoot() }
                                .pointerInput(focused.address, canMove, destinationIds) {
                                    if (!canMove || destinations.isEmpty()) return@pointerInput
                                    try {
                                        detectDragGesturesAfterLongPress(
                                            onDragStart = { offset ->
                                                moveCancelled = false
                                                draggingAddress = focused.address
                                                dragStart = handleBounds.topLeft + offset
                                                dragPoint = dragStart
                                            },
                                            onDragCancel = {
                                                if (draggingAddress != null) moveCancelled = true
                                                draggingAddress = null
                                            },
                                            onDragEnd = {
                                                val address = draggingAddress
                                                val target =
                                                    companionWindowDropTarget(dragPoint, dropBounds, destinationIds, destinationBounds)
                                                draggingAddress = null
                                                if (address != null &&
                                                    target != null
                                                ) {
                                                    move(address, target)
                                                } else if (address != null) {
                                                    moveCancelled = true
                                                }
                                            },
                                            onDrag = { change, delta ->
                                                change.consume()
                                                dragPoint += delta
                                            },
                                        )
                                    } finally {
                                        draggingAddress = null
                                    }
                                }.padding(horizontal = 12.dp).semantics {
                                    contentDescription = "Move focused window. Hold and drag to a workspace, or choose Move from the menu."
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Rounded.DragIndicator, null, Modifier.size(18.dp), tint = scheme.primary)
                            Text(
                                if (draggingAddress !=
                                    null
                                ) {
                                    "Drop on a workspace"
                                } else {
                                    "Hold to move"
                                },
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        Box {
                            OmarchyTextButton(onClick = {
                                moveMenu = true
                            }, enabled = canMove && destinations.isNotEmpty(), shape = RectangleShape) { Text("Move…") }
                            OmarchyDropdownMenu(expanded = moveMenu && canMove, onDismissRequest = { moveMenu = false }) {
                                destinations.forEach { workspace ->
                                    DropdownMenuItem(text = { Text("${workspace.id} · ${workspace.name}") }, onClick = {
                                        moveMenu = false
                                        move(focused.address, workspace.id)
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!arranging && hasArrangementUi) {
            OmarchyTextButton(onClick = {
                arranging = true
                gestureStatus = null
            }, enabled = true, shape = RoundedCornerShape(8.dp)) {
                Text("Arrange windows")
            }
        }
    }
}

internal fun companionWindowNeighbor(snapshot: DesktopCompanionSnapshot, step: Int): DesktopCompanionWindow? {
    val active = snapshot.workspaces.firstOrNull { it.active } ?: return null
    val windows = snapshot.windows.filter { it.workspaceId == active.id }.distinctBy { it.address }.sortedBy { it.address }
    if (windows.size < 2) return null
    val index = windows.indexOfFirst { it.focused }.coerceAtLeast(0)
    return windows[((index + step) % windows.size + windows.size) % windows.size]
}

internal fun companionMoveAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    address: String,
    workspaceId: Int,
): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported || "move_window_to_workspace" !in snapshot.capabilities) return null
    val window = snapshot.windows.firstOrNull { it.address == address } ?: return null
    if (!Regex("0x[0-9a-fA-F]+").matches(address) || address.length > 66) return null
    if (workspaceId <= 0 || workspaceId == window.workspaceId || snapshot.workspaces.none { it.id == workspaceId }) return null
    return DesktopCompanionAction("move_window_to_workspace", "$address@$workspaceId")
}

internal fun companionWindowStateAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    type: String,
    address: String,
): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported || "window_state" !in snapshot.capabilities) return null
    if (type != "fullscreen_window" && type != "floating_window") return null
    val activeWorkspace = snapshot.workspaces.firstOrNull { it.active }?.id ?: return null
    val window = snapshot.windows.firstOrNull { it.address == address } ?: return null
    if (window.workspaceId != activeWorkspace || !isCompanionWindowAddress(address)) return null
    return DesktopCompanionAction(type, address)
}

/** Resolves a completed drag against measured workspace targets; outside releases cancel. */
internal fun companionWindowDropTarget(
    dragPoint: Offset,
    dropBounds: Rect,
    destinationIds: List<Int>,
    destinationBounds: Map<Int, Rect>,
): Int? {
    if (!dropBounds.contains(dragPoint)) return null
    return destinationIds.firstOrNull { destinationBounds[it]?.contains(dragPoint) == true }
}

internal data class CompanionWindowTile(val address: String, val left: Float, val top: Float, val width: Float, val height: Float)

/** Fit compositor bounds without assuming one monitor, positive coordinates, or a particular scale. */
internal fun companionWindowLayout(windows: List<DesktopCompanionWindow>): List<CompanionWindowTile> {
    val valid = windows.take(256).filter { it.x != null && it.y != null && (it.width ?: 0) > 0 && (it.height ?: 0) > 0 }
    if (valid.isEmpty()) return emptyList()
    val left = valid.minOf { it.x!!.toDouble() }
    val top = valid.minOf { it.y!!.toDouble() }
    val width = valid.maxOf { it.x!!.toDouble() + it.width!! } - left
    val height = valid.maxOf { it.y!!.toDouble() + it.height!! } - top
    val extent = maxOf(width, height)
    return valid.map {
        CompanionWindowTile(
            it.address,
            ((it.x!!.toDouble() - left) / extent).toFloat(),
            ((it.y!!.toDouble() - top) / extent).toFloat(),
            (
                it.width!! /
                    extent
                ).toFloat(),
            (it.height!! / extent).toFloat(),
        )
    }
}

/** Hit testing uses the same letterboxed compositor geometry as the map. */
internal fun companionWindowAt(tiles: List<CompanionWindowTile>, width: Float, height: Float, position: Offset, inset: Float): String? {
    if (tiles.isEmpty() || width <= inset * 2 || height <= inset * 2) return null
    val extentX = tiles.maxOf { it.left + it.width }
    val extentY = tiles.maxOf { it.top + it.height }
    val scale = minOf((width - inset * 2) / extentX, (height - inset * 2) / extentY)
    val origin = Offset((width - extentX * scale) / 2, (height - extentY * scale) / 2)
    return tiles.asReversed().firstOrNull { tile ->
        Rect(
            origin.x + tile.left * scale,
            origin.y + tile.top * scale,
            origin.x + (tile.left + tile.width) * scale,
            origin.y + (tile.top + tile.height) * scale,
        ).contains(position)
    }?.address
}
