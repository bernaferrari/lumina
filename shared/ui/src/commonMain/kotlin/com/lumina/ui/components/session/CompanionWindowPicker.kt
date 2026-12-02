package com.lumina.ui.components.session

import com.lumina.ui.theme.LuminaCorners
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.protocol.*
import com.lumina.ui.components.LuminaSearchField
import com.lumina.ui.components.settings.SettingsDisclosure
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.platform.reducedMotionRequested
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

internal class WindowPickerState {
    var query by mutableStateOf("")
    var order by mutableStateOf(emptyList<String>())
    var showMaps by mutableStateOf(false)
    val list = LazyListState()
}

/** How long a committed arrangement waits for the host before the list puts it back. */
private const val PENDING_ARRANGEMENT_TIMEOUT_MILLIS = 4_000L

/**
 * The Windows panel: every workspace as its host tiles it, with its windows listed underneath.
 * Works as a phone picker or a desktop sidebar.
 *
 * Windows rearrange directly. Drag a row or map tile onto another workspace to move it there,
 * or onto another window in the current workspace to swap their tiles; release anywhere else to
 * cancel. From the keyboard, Space lifts the focused row, arrows choose where it goes, Enter
 * drops and Escape cancels; 1–9 sends it straight to a workspace, F toggles fullscreen and
 * T float. Nothing is offered that the host didn't advertise, and every change waits for the
 * host's snapshot to confirm it.
 */
@Composable
internal fun CompanionWindowPicker(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    onClose: () -> Unit,
    onFocused: () -> Unit = {},
    onArrange: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    state: WindowPickerState = remember(snapshot.generation) {
        WindowPickerState()
    },
    selection: SessionSelectionCoordinator = rememberSessionSelection(),
    pinned: Boolean = false,
    onPinToggle: (() -> Unit)? = null,
) {
    val l10nTheComputerCanT = stringResource(Res.string.session_the_computer_can_t_do_that)
    val l10nFullscreenAndFloatWork = stringResource(Res.string.session_fullscreen_and_float_work_on_the)
    val l10nTheComputerDidnT = stringResource(Res.string.session_the_computer_didn_t_apply_that)
    val l10nThereSNoWorkspace = stringResource(Res.string.session_there_s_no_workspace)
    val l10nWaitingForTheComputer = stringResource(Res.string.session_waiting_for_the_computer)
    val l10nSpaceMove = stringResource(Res.string.session_space_move)
    val l10n19Send = stringResource(Res.string.session_1_9_send)
    val l10nFFullTFloat = stringResource(Res.string.session_f_full_t_float)
    val l10nUnpinWindowsPanel = stringResource(Res.string.session_unpin_windows_panel)
    val l10nPinWindowsPanelTo = stringResource(Res.string.session_pin_windows_panel_to_left)
    val l10nDropToMoveIt = stringResource(Res.string.session_drop_to_move_it_here)
    val fineWindowGone = stringResource(Res.string.fine_window_gone)
    val fineControlsUnavailable = stringResource(Res.string.fine_controls_unavailable)
    val fineUnconfirmed = stringResource(Res.string.fine_unconfirmed)
    val fineWindows = stringResource(Res.string.fine_windows)
    val fineCloseWindows = stringResource(Res.string.fine_close_windows)
    val fineFindWindow = stringResource(Res.string.fine_find_window)
    val fineNoWindows = stringResource(Res.string.fine_no_windows)
    val fineNoMatches = stringResource(Res.string.fine_no_matches)
    val fineWorkspaceEmpty = stringResource(Res.string.fine_workspace_empty)
    val fineArrange = stringResource(Res.string.fine_arrange)
    var query by state::query
    var order by state::order
    val currentOrder = stableWindowOrder(order, snapshot.windows)
    SideEffect { if (order != currentOrder) order = currentOrder }
    val arrange = remember(snapshot.generation) { WindowArrangeController() }
    val abilities = WindowArrangeAbilities.of(snapshot, enabled)
    val groups = arrangedWindowGroups(windowPickerGroups(snapshot, currentOrder, query), arrange.pending)
    // The docked sidebar can show maps. In the modal picker the Arrange page owns the map.
    // A window on its way to another workspace has no geometry there until the host places it.
    val incoming = (arrange.pending?.target as? WindowDropTarget.Move)?.let { arrange.pending?.sourceAddress }
    val mapGroups = if (compact) {
        arrangedWindowGroups(windowPickerGroups(snapshot, currentOrder, ""), arrange.pending)
            .associate { group -> group.workspaceId to group.windows.filter { it.address != incoming && !it.minimized } }
    } else {
        emptyMap()
    }
    val hasMapDisclosure = mapGroups.values.any { positionedCompanionWindows(it).isNotEmpty() }
    val candidates = groups.flatMap { it.windows }
    var highlighted by remember(snapshot.generation) { mutableStateOf<String?>(null) }
    var rowFocused by remember { mutableStateOf(false) }
    var arrangeFeedback by remember(snapshot.generation) { mutableStateOf<String?>(null) }
    val pending = selection.requested
    val latestSnapshot by rememberUpdatedState(snapshot)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestInvoke by rememberUpdatedState(invoke)
    val latestFocused by rememberUpdatedState(onFocused)
    val latestGroups by rememberUpdatedState(groups)
    val latestAbilities by rememberUpdatedState(abilities)
    val list = state.list
    val scope = rememberCoroutineScope()
    val reducedMotion = reducedMotionRequested()
    val focusManager = LocalFocusManager.current
    arrange.resolve = { address, point -> resolveWindowDropTarget(latestSnapshot, latestAbilities, address, point, arrange.regions.values) }

    fun select(address: String) {
        val action = windowFocusAction(latestSnapshot, address, latestEnabled) ?: return
        if (pending == address) return
        if (latestSnapshot.windows.any { it.address == address && it.focused }) {
            latestFocused()
            return
        }
        selection.request(address)
        latestInvoke(action)
    }

    fun commit(address: String, target: WindowDropTarget) {
        val action = windowArrangeAction(latestSnapshot, latestEnabled, address, target)
        if (action == null) {
            arrangeFeedback = l10nTheComputerCanT
            return
        }
        val source = latestSnapshot.windows.firstOrNull { it.address == address }
        arrangeFeedback = null
        arrange.pending = PendingWindowArrangement(address, target, source?.x, source?.y)
        latestInvoke(action)
    }

    fun windowState(address: String, type: String): Boolean {
        val action = companionWindowStateAction(latestSnapshot, latestEnabled, type, address)?.scopedTo(latestSnapshot)
        if (action == null) {
            arrangeFeedback = l10nFullscreenAndFloatWork
        } else {
            arrangeFeedback = null
            latestInvoke(action)
        }
        return true
    }

    // The coordinator owns the observers (N11): a confirmed focus closes the
    // picker, and the verdict text renders from its state, never a local timer.
    LaunchedEffect(snapshot, enabled) { selection.observe(snapshot, enabled) }
    LaunchedEffect(selection.accepted) { if (selection.consumeAcceptance() != null) latestFocused() }
    // An arrangement shown ahead of the host clears once a snapshot reflects it, or reverts.
    LaunchedEffect(snapshot) { if (arrange.pending?.isReflectedIn(snapshot) == true) arrange.pending = null }
    LaunchedEffect(arrange.pending) {
        if (arrange.pending == null) return@LaunchedEffect
        delay(PENDING_ARRANGEMENT_TIMEOUT_MILLIS)
        if (arrange.pending != null) {
            arrange.pending = null
            arrangeFeedback = l10nTheComputerDidnT
        }
    }
    // Hold a dragged window near the list's edge and the list scrolls to reach the rest.
    var listBounds by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    val edge = with(LocalDensity.current) { 48.dp.toPx() }
    LaunchedEffect(arrange.dragging) {
        while (arrange.dragging) {
            withFrameNanos { }
            val y = arrange.pointer.y
            val speed = when {
                y < listBounds.top + edge -> -(listBounds.top + edge - y).coerceAtMost(edge) / 4f
                y > listBounds.bottom - edge -> (y - (listBounds.bottom - edge)).coerceAtMost(edge) / 4f
                else -> 0f
            }
            if (speed != 0f) {
                list.scrollBy(speed)
                arrange.refresh()
            }
        }
    }

    fun onRowKey(window: DesktopCompanionWindow, event: KeyEvent): Boolean {
        val down = event.type == KeyEventType.KeyDown
        val grabbed = arrange.keyboard && arrange.lifted(window.address)
        if (grabbed) {
            if (!down) return true
            when (event.key) {
                Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight -> {
                    val step = when (event.key) {
                        Key.DirectionUp -> WindowArrangeStep.Up
                        Key.DirectionDown -> WindowArrangeStep.Down
                        Key.DirectionLeft -> WindowArrangeStep.Left
                        else -> WindowArrangeStep.Right
                    }
                    arrange.target =
                        stepWindowDropTarget(latestSnapshot, latestAbilities, latestGroups, window.address, arrange.target, step)
                }
                Key.Enter, Key.NumPadEnter, Key.Spacebar -> arrange.finish(commit = true)?.let { (address, target) ->
                    commit(address, target)
                }
                Key.Escape -> arrange.finish(commit = false)
                else -> Unit
            }
            return true
        }
        val number = when (event.key) {
            Key.One -> 1
            Key.Two -> 2
            Key.Three -> 3
            Key.Four -> 4
            Key.Five -> 5
            Key.Six -> 6
            Key.Seven -> 7
            Key.Eight -> 8
            Key.Nine -> 9
            else -> null
        }
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false
        return when {
            event.key == Key.Spacebar && latestAbilities.any -> {
                if (down) {
                    arrangeFeedback = null
                    arrange.beginKeyboard(window.address)
                }
                true
            }
            number != null && latestAbilities.move -> {
                if (down) {
                    val target = WindowDropTarget.Move(number)
                    if (window.workspaceId != number && latestSnapshot.workspaces.any { it.id == number }) {
                        commit(window.address, target)
                    } else if (window.workspaceId != number) {
                        arrangeFeedback = l10nThereSNoWorkspace.fill(number)
                    }
                }
                true
            }
            event.key == Key.F && latestAbilities.windowState -> !down || windowState(window.address, "fullscreen_window")
            event.key == Key.T && latestAbilities.windowState -> !down || windowState(window.address, "floating_window")
            event.key == Key.DirectionDown || event.key == Key.DirectionUp -> {
                if (down) focusManager.moveFocus(if (event.key == Key.DirectionDown) FocusDirection.Down else FocusDirection.Up)
                true
            }
            else -> false
        }
    }

    val selectionFeedback = when (selection.failure) {
        SessionSelectionFailure.WindowGone -> fineWindowGone
        SessionSelectionFailure.Unavailable -> fineControlsUnavailable
        SessionSelectionFailure.Unconfirmed -> fineUnconfirmed
        else -> null
    }
    val lifted = arrange.source?.let { address -> snapshot.windows.firstOrNull { it.address == address } }
    val status: Pair<String, Boolean>? = when {
        lifted != null -> windowDropTargetLabel(snapshot, arrange.target, dragging = arrange.dragging).asString() to false
        selectionFeedback != null -> selectionFeedback to true
        arrangeFeedback != null -> arrangeFeedback!! to true
        arrange.pending != null -> l10nWaitingForTheComputer to false
        rowFocused && abilities.any -> buildList {
            add(l10nSpaceMove)
            if (abilities.move) add(l10n19Send)
            if (abilities.windowState) add(l10nFFullTFloat)
        }.joinToString(" · ") to false
        else -> null
    }
    val colors = MaterialTheme.colorScheme
    Box(modifier.fillMaxSize().background(colors.surface).windowArrangeOrigin(arrange)) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    fineWindows,
                    style = if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                )
                // The count belongs to the title it counts, not to the actions.
                Text(
                    snapshot.windows.distinctBy { it.address }.size.toString(),
                    Modifier.padding(start = 8.dp)
                        .background(colors.surfaceContainerHighest, LuminaCorners.Pane)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                if (onPinToggle != null) {
                    IconButton(onClick = onPinToggle) {
                        Icon(
                            with(com.lumina.ui.components.home.OmarchyHomeIcons) { if (pinned) PinFilled else Pin },
                            if (pinned) l10nUnpinWindowsPanel else l10nPinWindowsPanelTo,
                            // Upright and solid when pinned, tilted outline when loose: the usual pin convention.
                            Modifier.size(LuminaIconSize.Medium).rotate(if (pinned) 0f else 45f),
                            tint = if (pinned) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
                IconButton(onClick = onClose) {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Close, fineCloseWindows, Modifier.size(LuminaIconSize.Medium))
                }
            }
            WorkspaceLayoutPicker(snapshot, enabled, invoke, showWorkspace = true)
            LuminaSearchField(
                autoFocus = !compact, // The docked sidebar must not take keys from the remote screen.
                query = query,
                onQueryChange = {
                    query = it
                    highlighted = null
                },
                label = fineFindWindow,
                modifier = Modifier.padding(horizontal = 12.dp),
                colors = com.lumina.ui.components.filledSearchFieldColors(),
                onSubmit = { highlighted?.let(::select) },
                fieldModifier = Modifier.onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown, Key.DirectionUp -> {
                            val old = candidates.indexOfFirst { it.address == highlighted }
                            val index = if (event.key == Key.DirectionDown) {
                                (old + 1).coerceAtMost(candidates.lastIndex)
                            } else if (old < 0) {
                                candidates.lastIndex
                            } else {
                                (old - 1).coerceAtLeast(0)
                            }
                            candidates.getOrNull(index)?.let { candidate ->
                                highlighted = candidate.address
                                val groupIndex = groups.indexOfFirst { g -> g.workspaceId == candidate.workspaceId }
                                // Empty workspaces render one honest row each (RVW-S); count them
                                // so the highlighted row lands exactly, not one row off.
                                val emptyRows = groups.subList(0, groupIndex).count { it.windows.isEmpty() }
                                val rowIndex = index + groupIndex + emptyRows + 1 + if (hasMapDisclosure) 1 else 0
                                scope.launch { list.scrollToItem(rowIndex) }
                            }
                            true
                        }
                        Key.Enter -> {
                            highlighted?.let(::select)
                            true
                        }
                        Key.Escape -> {
                            onClose()
                            true
                        }
                        else -> false
                    }
                },
            )
            // Reserve one quiet status line. Host acknowledgements must not move
            // the search field or the windows underneath a pointer.
            val feedbackHeight = with(LocalDensity.current) {
                MaterialTheme.typography.bodySmall.lineHeight.toDp().coerceAtLeast(24.dp)
            }
            Box(Modifier.fillMaxWidth().height(feedbackHeight).padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
                status?.let { (text, error) ->
                    Text(
                        text,
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall,
                        color = when {
                            error -> colors.error
                            lifted != null -> colors.primary
                            else -> colors.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            LazyColumn(
                state = list,
                modifier = Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { listBounds = it.boundsInRoot() },
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
            ) {
                if (groups.isEmpty()) {
                    item {
                        Column(Modifier.padding(vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(if (query.isBlank()) fineNoWindows else fineNoMatches, style = MaterialTheme.typography.bodyMedium)
                            if (query.isNotBlank()) {
                                OmarchyTextButton(onClick = {
                                    query = ""
                                    highlighted = null
                                }) { Text(stringResource(Res.string.ui_show_all_windows_b21204)) }
                            }
                        }
                    }
                }
                if (hasMapDisclosure) {
                    item(key = "workspace-maps") {
                        SettingsDisclosure(
                            stringResource(Res.string.desktop_workspace_maps),
                            state.showMaps,
                        ) { state.showMaps = !state.showMaps }
                    }
                }
                groups.forEachIndexed { groupIndex, group ->
                    val moveTarget = (arrange.target as? WindowDropTarget.Move)?.workspaceId == group.workspaceId
                    item(key = "workspace:${group.workspaceId}") {
                        WorkspaceHeader(
                            group = group,
                            mapWindows = if (state.showMaps) mapGroups[group.workspaceId].orEmpty() else emptyList(),
                            snapshot = snapshot,
                            enabled = enabled,
                            compact = compact,
                            moveTarget = moveTarget,
                            controller = arrange,
                            reducedMotion = reducedMotion,
                            first = groupIndex == 0,
                            onSwitch = {
                                latestInvoke(DesktopCompanionAction("workspace", group.workspaceId.toString()).scopedTo(latestSnapshot))
                            },
                            onFocusWindow = ::select,
                            dragSource = { address ->
                                windowDragSource(
                                    arrange,
                                    address,
                                    abilities.any,
                                    200.dp,
                                    LocalPinnableContainer.current,
                                    onDrop = ::commit,
                                    onCancel = {},
                                )
                            },
                            modifier = Modifier.animateItem(
                                fadeInSpec = null,
                                fadeOutSpec = null,
                                placementSpec = if (reducedMotion) null else spring(stiffness = Spring.StiffnessMediumLow),
                            ).windowArrangeRegion(arrange, "workspace:${group.workspaceId}", group.workspaceId, null),
                        )
                    }
                    if (group.windows.isEmpty()) {
                        // The workspace exists; it just has nothing in it (RVW-S).
                        item(key = "workspace-empty:${group.workspaceId}") {
                            Text(
                                if (moveTarget) l10nDropToMoveIt else fineWorkspaceEmpty,
                                Modifier.fillMaxWidth()
                                    .windowArrangeRegion(arrange, "workspace-empty:${group.workspaceId}", group.workspaceId, null)
                                    .background(if (moveTarget) colors.primary.copy(alpha = 0.06f) else colors.surface)
                                    .border(1.dp, if (moveTarget) colors.primary else colors.outlineVariant)
                                    .padding(horizontal = 12.dp, vertical = 12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (moveTarget) colors.primary else colors.onSurfaceVariant,
                            )
                        }
                    }
                    items(group.windows, key = { "${snapshot.generation}:${it.address}" }) { window ->
                        val swap = arrange.target as? WindowDropTarget.Swap
                        PickerWindowRow(
                            window,
                            snapshot,
                            enabled,
                            highlighted = window.address == highlighted,
                            pending = window.address == pending ||
                                (arrange.pending?.sourceAddress == window.address),
                            onFocus = {
                                highlighted = window.address
                            },
                            onFocusChanged = { rowFocused = it },
                            onSelect = { select(window.address) },
                            invoke = invoke,
                            compact = compact,
                            groupLast = window.address == group.windows.lastOrNull()?.address,
                            controller = arrange,
                            moveTarget = moveTarget,
                            swapEdge = swap?.takeIf { it.targetAddress == window.address }?.placement,
                            abilities = abilities,
                            onKey = { onRowKey(window, it) },
                            onCommit = ::commit,
                            onWindowState = { type -> windowState(window.address, type) },
                            modifier = Modifier.animateItem(
                                fadeInSpec = if (reducedMotion) null else tween(160),
                                fadeOutSpec = if (reducedMotion) null else tween(120),
                                placementSpec = if (reducedMotion) null else spring(stiffness = Spring.StiffnessMediumLow),
                            ).windowArrangeRegion(arrange, "window:${window.address}", group.workspaceId, window.address),
                        )
                    }
                }
            }
            if (onArrange != null) {
                HorizontalDivider()
                // Arranging is the sheet's second job, so it reads as a real action, not a link.
                com.lumina.ui.components.OmarchyOutlinedButton(
                    onClick = onArrange,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 48.dp),
                ) {
                    androidx.compose.material3.Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Grid,
                        null,
                        Modifier.size(LuminaIconSize.Small),
                    )
                    androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
                    Text(fineArrange)
                }
            }
        }
        if (arrange.dragging && lifted != null) WindowDragGhost(arrange, lifted, reducedMotion)
    }
}
