package com.luminaflex.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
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
    var draggingAddress by remember { mutableStateOf<String?>(null) }
    var dragPoint by remember { mutableStateOf(Offset.Zero) }
    var dragStart by remember { mutableStateOf(Offset.Zero) }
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
    val mapTextStyle = MaterialTheme.typography.labelSmall.copy(color = scheme.onSurface)

    fun focusStep(step: Int) {
        if (!latestEnabled) return
        companionWindowNeighbor(latestSnapshot, step)?.let { latestInvoke(DesktopCompanionAction("focus_window", it.address)) }
    }
    fun move(address: String, workspace: Int) {
        companionMoveAction(latestSnapshot, latestEnabled, address, workspace)?.let(latestInvoke)
    }

    CompanionSection("Window overview")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (geometry.isNotEmpty()) {
            Canvas(
                Modifier.fillMaxWidth().height(96.dp).background(scheme.surfaceContainerLow).semantics {
                    contentDescription =
                        "Layout preview of ${geometry.size} windows. App content is not streamed. Use the window controls below."
                },
            ) {
                val inset = 8.dp.toPx()
                val extentX = geometry.maxOf { it.left + it.width }
                val extentY = geometry.maxOf { it.top + it.height }
                val scale = minOf((size.width - inset * 2) / extentX, (size.height - inset * 2) / extentY)
                val origin = Offset((size.width - extentX * scale) / 2, (size.height - extentY * scale) / 2)
                geometry.forEach { tile ->
                    val x = origin.x + tile.left * scale
                    val y = origin.y + tile.top * scale
                    val tileSize = Size(tile.width * scale, tile.height * scale)
                    drawRect(
                        if (tile.address ==
                            focused.address
                        ) {
                            scheme.primary.copy(alpha = 0.15f)
                        } else {
                            scheme.onSurface.copy(alpha = 0.04f)
                        },
                        Offset(x, y),
                        tileSize,
                    )
                    drawRect(
                        if (tile.address ==
                            focused.address
                        ) {
                            scheme.primary
                        } else {
                            scheme.outline
                        },
                        Offset(x, y),
                        tileSize,
                        style = Stroke(1.dp.toPx()),
                    )
                    if (tileSize.width > 40.dp.toPx() && tileSize.height > 24.dp.toPx()) {
                        val label = windows.firstOrNull { it.address == tile.address }?.app.orEmpty()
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
            Text("Desktop layout · no video", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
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
            shape = RectangleShape,
            border = BorderStroke(1.dp, scheme.primary),
            color = scheme.surface,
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
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${windows.indexOf(focused) + 1}/${windows.size} · swipe to focus",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { focusStep(1) }, enabled = enabled && windows.size > 1) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Focus next window")
                    }
                }
                if ("move_window_to_workspace" in snapshot.capabilities) {
                    HorizontalDivider(color = scheme.outlineVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            Modifier.weight(1f).heightIn(min = 48.dp).graphicsLayer {
                                if (draggingAddress != null) {
                                    translationX = dragPoint.x - dragStart.x
                                    translationY = dragPoint.y - dragStart.y
                                }
                            }.background(scheme.surface).onGloballyPositioned { handleBounds = it.boundsInRoot() }
                                .pointerInput(focused.address, canMove, destinationIds) {
                                    if (!canMove || destinations.isEmpty()) return@pointerInput
                                    try {
                                        detectDragGesturesAfterLongPress(
                                            onDragStart = { offset ->
                                                draggingAddress = focused.address
                                                dragStart = handleBounds.topLeft + offset
                                                dragPoint = dragStart
                                            },
                                            onDragCancel = { draggingAddress = null },
                                            onDragEnd = {
                                                val address = draggingAddress
                                                val target = if (dropBounds.contains(dragPoint)) {
                                                    destinationIds.firstOrNull {
                                                        destinationBounds[it]?.contains(dragPoint) ==
                                                            true
                                                    }
                                                } else {
                                                    null
                                                }
                                                draggingAddress = null
                                                if (address != null && target != null) move(address, target)
                                            },
                                            onDrag = { change, delta ->
                                                change.consume()
                                                dragPoint += delta
                                            },
                                        )
                                    } finally {
                                        draggingAddress = null
                                    }
                                }.padding(horizontal = 12.dp),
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
        if ("move_window_to_workspace" in snapshot.capabilities && destinations.isNotEmpty()) {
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
                        shape = RectangleShape,
                        border = BorderStroke(1.dp, if (draggingAddress != null) scheme.primary else scheme.outlineVariant),
                    ) {
                        Box(
                            Modifier.heightIn(min = 48.dp).widthIn(min = 64.dp).padding(horizontal = 12.dp),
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
                } else {
                    "Move keeps your current workspace open"
                },
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
            )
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
