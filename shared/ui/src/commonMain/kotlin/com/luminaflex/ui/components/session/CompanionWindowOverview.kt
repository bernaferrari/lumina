package com.luminaflex.ui.components.session

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.draw.drawWithContent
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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.engine.protocol.DesktopCompanionWindow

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
    val destinations = snapshot.workspaces.filter { it.id > 0 && it.id != focused.workspaceId }.distinctBy { it.id }
    var moveMenu by remember { mutableStateOf(false) }
    var arranging by rememberSaveable(active.id) { mutableStateOf(false) }
    var draggingAddress by remember { mutableStateOf<String?>(null) }
    var dragPoint by remember { mutableStateOf(Offset.Zero) }
    var dragStart by remember { mutableStateOf(Offset.Zero) }
    var moveCancelled by remember { mutableStateOf(false) }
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
    val monogramStyle = MaterialTheme.typography.headlineLarge.copy(color = scheme.primary, fontSize = 32.sp)

    fun focusStep(step: Int) {
        if (!latestEnabled) return
        companionWindowNeighbor(latestSnapshot, step)?.let { latestInvoke(DesktopCompanionAction("focus_window", it.address)) }
    }
    fun move(address: String, workspace: Int) {
        companionMoveAction(latestSnapshot, latestEnabled, address, workspace)?.let(latestInvoke)
    }


    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (geometry.isNotEmpty()) {
            Canvas(
                Modifier.fillMaxWidth().height(192.dp).zIndex(if (draggingAddress != null) 2f else 0f).onGloballyPositioned { mapBounds = it.boundsInRoot() }
                    .pointerInput(geometry, enabled) {
                        detectTapGestures { position ->
                            if (latestEnabled) companionWindowAt(geometry, size.width.toFloat(), size.height.toFloat(), position, 8.dp.toPx())?.let {
                                latestInvoke(DesktopCompanionAction("focus_window", it))
                            }
                        }
                    }
                    .pointerInput(geometry, canMove, destinationIds) {
                        if (!canMove || destinations.isEmpty()) return@pointerInput
                        try {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { position ->
                                    draggingAddress = companionWindowAt(geometry, size.width.toFloat(), size.height.toFloat(), position, 8.dp.toPx())
                                    if (draggingAddress != null) {
                                        moveCancelled = false
                                        arranging = true
                                        dragStart = mapBounds.topLeft + position
                                        dragPoint = dragStart
                                    }
                                },
                                onDragCancel = {
                                    if (draggingAddress != null) moveCancelled = true
                                    draggingAddress = null
                                },
                                onDragEnd = {
                                    val address = draggingAddress
                                    val target = companionWindowDropTarget(dragPoint, dropBounds, destinationIds, destinationBounds)
                                    draggingAddress = null
                                    if (address != null && target != null) move(address, target) else if (address != null) moveCancelled = true
                                },
                                onDrag = { change, amount -> if (draggingAddress != null) { change.consume(); dragPoint += amount } },
                            )
                        } finally { draggingAddress = null }
                    }.semantics {
                        contentDescription = "Workspace layout. Tap a window to focus; hold to move. No live video. Equivalent controls below."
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
                        style = Stroke(if (tile.address == draggingAddress || tile.address == focused.address) 2.dp.toPx() else 1.dp.toPx()),
                    )
                    if (tileSize.width > 40.dp.toPx() && tileSize.height > 24.dp.toPx()) {
                        val window = windows.firstOrNull { it.address == tile.address }
                        val label = window?.app.orEmpty()
                        if (tileSize.height > 96.dp.toPx() && tileSize.width > 72.dp.toPx()) {
                            val monogram = textMeasurer.measure(label.take(1).uppercase(), monogramStyle)
                            drawText(monogram, topLeft = Offset(x + (tileSize.width - monogram.size.width) / 2, y + (tileSize.height - monogram.size.height) / 2))
                        }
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
                }
            }
            Text(when { draggingAddress != null -> "Release over a workspace to move"; !enabled -> "View only"; canMove -> "Tap to focus · hold to move"; else -> "Tap a window to focus" }, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            Text("Layout only · live video not connected", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        }
        if (arranging && "move_window_to_workspace" in snapshot.capabilities && destinations.isNotEmpty()) {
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
                        shape = RoundedCornerShape(10.dp),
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
                        IconButton(onClick = { arranging = false }) { Icon(Icons.Rounded.Close, "Done arranging") }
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
                                                val target = companionWindowDropTarget(dragPoint, dropBounds, destinationIds, destinationBounds)
                                                draggingAddress = null
                                                if (address != null && target != null) move(address, target) else if (address != null) moveCancelled = true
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
                            TextButton(onClick = {
                                moveMenu = true
                            }, enabled = canMove && destinations.isNotEmpty(), shape = RectangleShape) { Text("Move…") }
                            DropdownMenu(expanded = moveMenu && canMove, onDismissRequest = { moveMenu = false }) {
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
        if (!arranging && "move_window_to_workspace" in snapshot.capabilities && destinations.isNotEmpty()) {
            TextButton(onClick = { arranging = !arranging }, enabled = enabled, shape = RoundedCornerShape(8.dp)) {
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
        Rect(origin.x + tile.left * scale, origin.y + tile.top * scale,
            origin.x + (tile.left + tile.width) * scale, origin.y + (tile.top + tile.height) * scale).contains(position)
    }?.address
}
