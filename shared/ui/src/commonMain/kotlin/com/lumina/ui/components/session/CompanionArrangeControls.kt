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
import com.lumina.ui.text.asString
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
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
    val l10nUnavailableHostTileReorder = stringResource(Res.string.session_unavailable_host_tile_reorder_dispatch_is)
    val l10nUnavailableHostTileResize = stringResource(Res.string.session_unavailable_host_tile_resize_dispatch_is)
    val l10nUnavailableHostWindowState = stringResource(Res.string.session_unavailable_host_window_state_dispatch_is)
    val l10nHoldTheFocusedTile = stringResource(Res.string.session_hold_the_focused_tile_and_release)
    val l10nTileReorderUnavailableThis = stringResource(Res.string.session_tile_reorder_unavailable_this_host_has)
    val l10nWindow = stringResource(Res.string.session_window)
    val l10nHoldTheFocusedTile2 = stringResource(Res.string.session_hold_the_focused_tile_s_corner)
    val l10nTileResizeUnavailableThis = stringResource(Res.string.session_tile_resize_unavailable_this_host_has)
    val scheme = MaterialTheme.colorScheme
    val focusedName = focused.app.takeIf { it.isNotBlank() }?.let(::verbatim) ?: uiText(Res.string.sui_arrange_window_fallback)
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
                    if (!canReorder) stateDescription = l10nUnavailableHostTileReorder
                },
            ) { Text(stringResource(Res.string.ui_reorder_tiles_61a380)) }
            OmarchyTextButton(
                onClick = {
                    arrangement.arrangementMode = COMPANION_ARRANGEMENT_MODE_RESIZE
                    arrangement.gestureStatus = null
                },
                enabled = geometry.isNotEmpty(),
                modifier = Modifier.heightIn(min = 48.dp).semantics {
                    if (!canResize) stateDescription = l10nUnavailableHostTileResize
                },
            ) { Text(stringResource(Res.string.ui_resize_tile_d42cf5)) }
            OmarchyTextButton(
                onClick = {
                    arrangement.arrangementMode = COMPANION_ARRANGEMENT_MODE_FULLSCREEN
                    arrangement.gestureStatus = null
                },
                enabled = windows.isNotEmpty(),
                modifier = Modifier.heightIn(min = 48.dp).semantics {
                    if (!canWindowState) stateDescription = l10nUnavailableHostWindowState
                },
            ) { Text(stringResource(Res.string.ui_fullscreen_drop_a2db9e)) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OmarchyTextButton(
                onClick = {
                    companionWindowStateAction(latestSnapshot, latestEnabled, "fullscreen_window", focused.address)
                        ?.let {
                            arrangement.gestureStatus = CompanionArrangementStatus(
                                uiText(Res.string.sui_arrange_fullscreen_toggle_committed, focusedName),
                            )
                            latestInvoke(it)
                        }
                },
                enabled = canWindowState,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                    if (!canWindowState) stateDescription = l10nUnavailableHostWindowState
                },
            ) { Text(stringResource(Res.string.companion_remote_pad_fullscreen)) }
            OmarchyTextButton(
                onClick = {
                    companionWindowStateAction(latestSnapshot, latestEnabled, "floating_window", focused.address)
                        ?.let {
                            arrangement.gestureStatus = CompanionArrangementStatus(
                                uiText(Res.string.sui_arrange_float_toggle_committed, focusedName),
                            )
                            latestInvoke(it)
                        }
                },
                enabled = canWindowState,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                    if (!canWindowState) stateDescription = l10nUnavailableHostWindowState
                },
            ) { Text(stringResource(Res.string.ui_float_tile_7e132b)) }
        }
        when (arrangement.arrangementMode) {
            COMPANION_ARRANGEMENT_MODE_REORDER -> {
                Text(
                    if (canReorder) {
                        l10nHoldTheFocusedTile
                    } else {
                        l10nTileReorderUnavailableThis
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (canReorder) scheme.onSurfaceVariant else scheme.error,
                    modifier = Modifier.semantics {
                        if (!canReorder) stateDescription = l10nUnavailableHostTileReorder
                    },
                )
                windows.filter { it.address != focused.address }.forEach { targetWindow ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            targetWindow.app.ifBlank { targetWindow.title.ifBlank { l10nWindow } },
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
                        l10nHoldTheFocusedTile2
                    } else {
                        l10nTileResizeUnavailableThis
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (canResize) scheme.onSurfaceVariant else scheme.error,
                    modifier = Modifier.semantics {
                        if (!canResize) stateDescription = l10nUnavailableHostTileResize
                    },
                )
                val currentWidth = focused.width ?: 0
                val currentHeight = focused.height ?: 0
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(
                        Res.string.sui_resize_wider to (currentWidth + 80 to currentHeight),
                        Res.string.sui_resize_narrower to ((currentWidth - 80).coerceAtLeast(1) to currentHeight),
                        Res.string.sui_resize_taller to (currentWidth to currentHeight + 80),
                        Res.string.sui_resize_shorter to (currentWidth to (currentHeight - 80).coerceAtLeast(1)),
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
                        ) { Text(stringResource(label), maxLines = 1) }
                    }
                }
            }
        }
        arrangement.gestureStatus?.let { status ->
            Text(
                status.text.asString(),
                style = MaterialTheme.typography.labelSmall,
                color = if (status.error) scheme.error else scheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}
