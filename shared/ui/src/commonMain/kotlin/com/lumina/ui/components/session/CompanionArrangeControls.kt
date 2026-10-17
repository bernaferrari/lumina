package com.lumina.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** The arranging controls under the window map: mode buttons, window-state toggles and per-mode actions. */
@Composable
internal fun CompanionArrangeControls(
    arrangement: CompanionArrangementState,
    windows: List<DesktopCompanionWindow>,
    destinations: List<DesktopCompanionWorkspace>,
    geometry: List<CompanionWindowTile>,
    focused: DesktopCompanionWindow,
    canReorder: Boolean,
    canResize: Boolean,
    canWindowState: Boolean,
    latestSnapshot: DesktopCompanionSnapshot,
    latestEnabled: Boolean,
    latestInvoke: (DesktopCompanionAction) -> Unit,
    applyGestureResult: (CompanionWindowGestureResult) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val localizedDoneArranging = stringResource(Res.string.ui_done_arranging_a1016e)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(Res.string.ui_arrange_focused_window_dfe2a7), style = MaterialTheme.typography.labelLarge)
                Text(
                    stringResource(Res.string.ui_drag_is_optional_buttons_below_perform_the_sa_d975e2),
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = {
                arrangement.arranging = false
                arrangement.draggingAddress = null
                arrangement.draggingMode = null
            }) {
                Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Close, localizedDoneArranging)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OmarchyTextButton(
                onClick = {
                    arrangement.arrangementMode = COMPANION_ARRANGEMENT_MODE_WORKSPACE_MOVE
                    arrangement.gestureStatus = null
                },
                enabled = destinations.isNotEmpty(),
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(stringResource(Res.string.ui_workspace_87bb59)) }
            OmarchyTextButton(
                onClick = {
                    arrangement.arrangementMode = COMPANION_ARRANGEMENT_MODE_REORDER
                    arrangement.gestureStatus = null
                },
                enabled = windows.size > 1,
                modifier = Modifier.heightIn(min = 48.dp).semantics {
                    if (!canReorder) stateDescription = "Unavailable: host tile reorder dispatch is not advertised."
                },
            ) { Text(stringResource(Res.string.ui_reorder_tiles_61a380)) }
            OmarchyTextButton(
                onClick = {
                    arrangement.arrangementMode = COMPANION_ARRANGEMENT_MODE_RESIZE
                    arrangement.gestureStatus = null
                },
                enabled = geometry.isNotEmpty(),
                modifier = Modifier.heightIn(min = 48.dp).semantics {
                    if (!canResize) stateDescription = "Unavailable: host tile resize dispatch is not advertised."
                },
            ) { Text(stringResource(Res.string.ui_resize_tile_d42cf5)) }
            OmarchyTextButton(
                onClick = {
                    arrangement.arrangementMode = COMPANION_ARRANGEMENT_MODE_FULLSCREEN
                    arrangement.gestureStatus = null
                },
                enabled = windows.isNotEmpty(),
                modifier = Modifier.heightIn(min = 48.dp).semantics {
                    if (!canWindowState) stateDescription = "Unavailable: host window state dispatch is not advertised."
                },
            ) { Text(stringResource(Res.string.ui_fullscreen_drop_a2db9e)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OmarchyTextButton(
                onClick = {
                    companionWindowStateAction(latestSnapshot, latestEnabled, "fullscreen_window", focused.address)
                        ?.let {
                            arrangement.gestureStatus = "Fullscreen toggle committed for ${focused.app.ifBlank { "window" }}."
                            latestInvoke(it)
                        }
                },
                enabled = canWindowState,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                    if (!canWindowState) stateDescription = "Unavailable: host window state dispatch is not advertised."
                },
            ) { Text(stringResource(Res.string.companion_remote_pad_fullscreen)) }
            OmarchyTextButton(
                onClick = {
                    companionWindowStateAction(latestSnapshot, latestEnabled, "floating_window", focused.address)
                        ?.let {
                            arrangement.gestureStatus = "Float/tile toggle committed for ${focused.app.ifBlank { "window" }}."
                            latestInvoke(it)
                        }
                },
                enabled = canWindowState,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                    if (!canWindowState) stateDescription = "Unavailable: host window state dispatch is not advertised."
                },
            ) { Text(stringResource(Res.string.ui_float_tile_7e132b)) }
        }
        when (arrangement.arrangementMode) {
            COMPANION_ARRANGEMENT_MODE_REORDER -> {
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
                        ) { Text(stringResource(Res.string.ui_before_9bb725)) }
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
                        ) { Text(stringResource(Res.string.ui_after_7b68fe)) }
                    }
                }
            }
            COMPANION_ARRANGEMENT_MODE_RESIZE -> {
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
        arrangement.gestureStatus?.let { status ->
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
