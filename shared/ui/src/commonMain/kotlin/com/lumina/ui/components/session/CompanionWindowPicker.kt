package com.lumina.ui.components.session

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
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
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.platform.reducedMotionRequested
import com.lumina.ui.res.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

internal class WindowPickerState {
    var query by mutableStateOf("")
    var order by mutableStateOf(emptyList<String>())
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
    // The maps show each workspace whole, even while a search narrows the list.
    // A window on its way to another workspace has no geometry there until the host places it.
    val incoming = (arrange.pending?.target as? WindowDropTarget.Move)?.let { arrange.pending?.sourceAddress }
    val mapGroups = arrangedWindowGroups(windowPickerGroups(snapshot, currentOrder, ""), arrange.pending)
        .associate { group -> group.workspaceId to group.windows.filter { it.address != incoming } }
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
            arrangeFeedback = "The computer can’t do that right now"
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
            arrangeFeedback = "Fullscreen and float work on the current workspace"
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
            arrangeFeedback = "The computer didn’t apply that change"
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
                        arrangeFeedback = "There’s no workspace $number"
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
        lifted != null -> windowDropTargetLabel(snapshot, arrange.target, dragging = arrange.dragging) to false
        selectionFeedback != null -> selectionFeedback to true
        arrangeFeedback != null -> arrangeFeedback!! to true
        arrange.pending != null -> "Waiting for the computer…" to false
        rowFocused && abilities.any -> buildList {
            add("Space move")
            if (abilities.move) add("1–9 send")
            if (abilities.windowState) add("F full · T float")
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
                        .background(colors.surfaceContainerHighest, RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                if (onPinToggle != null) {
                    IconButton(onClick = onPinToggle, Modifier.size(40.dp)) {
                        Icon(
                            with(com.lumina.ui.components.home.OmarchyHomeIcons) { if (pinned) PinFilled else Pin },
                            if (pinned) "Unpin Windows panel" else "Pin Windows panel to left",
                            // Upright and solid when pinned, tilted outline when loose: the usual pin convention.
                            Modifier.size(18.dp).rotate(if (pinned) 0f else 45f),
                            tint = if (pinned) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
                IconButton(onClick = onClose, Modifier.size(40.dp)) {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Close, fineCloseWindows, Modifier.size(20.dp))
                }
            }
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
                                scope.launch { list.scrollToItem(index + groupIndex + emptyRows + 1) }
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
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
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
                groups.forEachIndexed { groupIndex, group ->
                    val moveTarget = (arrange.target as? WindowDropTarget.Move)?.workspaceId == group.workspaceId
                    item(key = "workspace:${group.workspaceId}") {
                        WorkspaceHeader(
                            group = group,
                            mapWindows = mapGroups[group.workspaceId].orEmpty(),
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
                                if (moveTarget) "Drop to move it here" else fineWorkspaceEmpty,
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
                OmarchyTextButton(onClick = onArrange, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(fineArrange) }
            }
        }
        if (arrange.dragging && lifted != null) WindowDragGhost(arrange, lifted, reducedMotion)
    }
}

/**
 * A workspace's heading: its number and name (tap to switch to it), and a map of how its
 * windows are tiled. The whole group lights up when a dragged window would move here.
 */
@Composable
private fun WorkspaceHeader(
    group: WindowPickerGroup,
    mapWindows: List<DesktopCompanionWindow>,
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    compact: Boolean,
    moveTarget: Boolean,
    controller: WindowArrangeController,
    reducedMotion: Boolean,
    first: Boolean,
    onSwitch: () -> Unit,
    onFocusWindow: (String) -> Unit,
    dragSource: @Composable Modifier.(String) -> Modifier,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val workspace = snapshot.workspaces.firstOrNull { it.id == group.workspaceId }
    val active = workspace?.active == true
    val border by animateColorAsState(if (moveTarget) colors.primary else colors.outlineVariant, tween(if (reducedMotion) 0 else 140))
    val fill by animateColorAsState(
        if (moveTarget) colors.primary.copy(alpha = 0.10f) else colors.onSurface.copy(alpha = 0.025f),
        tween(if (reducedMotion) 0 else 140),
    )
    // An unnamed workspace reads by what's on it ("nvim · Alacritty"), not "Workspace" again.
    val name = if (group.name == group.workspaceId.toString()) {
        group.windows.map { it.app.ifBlank { it.title } }.filter { it.isNotBlank() }.distinct().joinToString(" · ")
            .ifBlank { "Empty" }
    } else {
        group.name
    }
    Column(modifier.fillMaxWidth().padding(top = if (first) 0.dp else 12.dp).background(fill).border(1.dp, border)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp)
                .clickable(enabled = enabled && workspace != null, role = Role.Button, onClick = onSwitch)
                .semantics {
                    contentDescription = "Workspace ${group.workspaceId}, $name, ${group.windows.size} windows" +
                        if (active) ", current" else ""
                }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // "1 Code": the workspace number in the accent, as Hyprland's bar shows it; the
            // current workspace's number is filled, like the bar's active square.
            Box(
                Modifier.background(
                    if (active) colors.primary else androidx.compose.ui.graphics.Color.Transparent,
                    RoundedCornerShape(2.dp),
                )
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            ) {
                Text(
                    group.workspaceId.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) colors.onPrimary else colors.primary,
                )
            }
            Text(
                name,
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (moveTarget) "Move here" else group.windows.size.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = if (moveTarget) colors.primary else colors.onSurfaceVariant,
            )
        }
        if (mapWindows.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 10.dp)) {
                WorkspaceMiniMap(
                    windows = mapWindows,
                    controller = controller,
                    isMoveTarget = moveTarget,
                    maxHeight = if (compact) 88.dp else 112.dp,
                    reducedMotion = reducedMotion,
                    enabled = enabled,
                    onFocus = onFocusWindow,
                    dragSource = dragSource,
                )
            }
        }
    }
}

@Composable
private fun PickerWindowRow(
    window: DesktopCompanionWindow,
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    highlighted: Boolean,
    pending: Boolean,
    onFocus: () -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    onSelect: () -> Unit,
    invoke: (DesktopCompanionAction) -> Unit,
    compact: Boolean,
    groupLast: Boolean,
    controller: WindowArrangeController,
    moveTarget: Boolean,
    swapEdge: CompanionWindowReorderPlacement?,
    abilities: WindowArrangeAbilities,
    onKey: (KeyEvent) -> Boolean,
    onCommit: (String, WindowDropTarget) -> Unit,
    onWindowState: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val localizedCurrentWindow = stringResource(Res.string.ui_current_window_eaa1ee)

    val colors = MaterialTheme.colorScheme
    var options by remember(window.address, snapshot.generation) { mutableStateOf(false) }
    val title = window.title.ifBlank { window.app.ifBlank { "Untitled window" } }
    val lifted = controller.lifted(window.address)
    val grabbed = lifted && controller.keyboard
    val interaction = remember { MutableInteractionSource() }
    val hovering by interaction.collectIsHoveredAsState()
    DisposableEffect(hovering) {
        if (hovering) controller.hovered = window.address
        onDispose { if (controller.hovered == window.address) controller.hovered = null }
    }
    val mapHover = controller.hovered == window.address && !hovering
    val activeWorkspace = snapshot.workspaces.firstOrNull { it.active }?.id
    val background = when {
        grabbed -> colors.primary.copy(alpha = .16f)
        window.focused -> colors.primary.copy(alpha = .14f)
        moveTarget -> colors.primary.copy(alpha = .06f)
        mapHover -> colors.onSurface.copy(alpha = .06f)
        else -> colors.surface
    }
    Row(
        modifier.fillMaxWidth()
            .alpha(if (lifted && controller.dragging) 0.4f else 1f)
            .background(background)
            .drawBehind {
                val line = if (moveTarget) colors.primary else colors.outlineVariant
                drawLine(line, Offset.Zero, Offset(0f, size.height), 1.dp.toPx())
                drawLine(line, Offset(size.width, 0f), Offset(size.width, size.height), 1.dp.toPx())
                drawLine(
                    line.copy(alpha = if (groupLast) line.alpha else .12f),
                    Offset(if (groupLast) 0f else 46.dp.toPx(), size.height),
                    Offset(size.width, size.height),
                    1.dp.toPx(),
                )
                if (window.focused) {
                    drawLine(
                        colors.primary,
                        Offset(1.dp.toPx(), 12.dp.toPx()),
                        Offset(
                            1.dp.toPx(),
                            size.height - 12.dp.toPx(),
                        ),
                        2.dp.toPx(),
                    )
                }
                // Where a swap would put the lifted window: a bar on this row's near edge.
                swapEdge?.let { edge ->
                    val y = if (edge == CompanionWindowReorderPlacement.BEFORE) 1.dp.toPx() else size.height - 1.dp.toPx()
                    drawLine(colors.primary, Offset(0f, y), Offset(size.width, y), 3.dp.toPx())
                }
            }
            .then(if (highlighted || grabbed) Modifier.border(1.dp, colors.primary) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = if (compact) 60.dp else 65.dp)
                .onFocusChanged {
                    if (it.isFocused) onFocus()
                    onFocusChanged(it.isFocused)
                }
                .onPreviewKeyEvent(onKey)
                .hoverable(interaction)
                .windowDragSource(
                    controller,
                    window.address,
                    abilities.any,
                    200.dp,
                    LocalPinnableContainer.current,
                    onDrop = onCommit,
                    onCancel = {},
                )
                .clickable(enabled = enabled, role = Role.Button, onClick = onSelect).padding(horizontal = 9.dp, vertical = 6.dp)
                .semantics {
                    contentDescription = "Open $title, ${window.app}"
                    selected = window.focused
                    if (pending) stateDescription = "Waiting for computer"
                    if (grabbed) stateDescription = "Lifted"
                    // The same arrangements as dragging, for assistive technology.
                    customActions = buildList {
                        if (abilities.move) {
                            snapshot.workspaces.filter { it.id > 0 && it.id != window.workspaceId }.forEach { workspace ->
                                add(
                                    CustomAccessibilityAction("Move to ${workspaceLabel(snapshot, workspace.id)}") {
                                        onCommit(window.address, WindowDropTarget.Move(workspace.id))
                                        true
                                    },
                                )
                            }
                        }
                        if (abilities.windowState && window.workspaceId == activeWorkspace) {
                            add(
                                CustomAccessibilityAction("Toggle fullscreen") {
                                    onWindowState("fullscreen_window")
                                    true
                                },
                            )
                            add(
                                CustomAccessibilityAction(if (window.floating) "Tile window" else "Float window") {
                                    onWindowState("floating_window")
                                    true
                                },
                            )
                        }
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                color = colors.primary.copy(alpha = .07f),
                shape = RoundedCornerShape(4.dp),
                border = BorderStroke(1.dp, colors.primary.copy(alpha = if (mapHover || grabbed) .6f else .20f)),
                modifier = Modifier.size(if (compact) 28.dp else 33.dp),
            ) {
                Box(contentAlignment = Alignment.Center) { WindowAppGlyph(window, if (compact) 18.dp else 20.dp, colors.primary) }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    title,
                    style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    buildString {
                        append(window.app.ifBlank { "Window" })
                        if (window.floating) append(" · floating")
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = if (compact) 10.sp else 11.sp),
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (pending) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            } else if (grabbed) {
                Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Drag, null, Modifier.size(16.dp), tint = colors.primary)
            } else if (window.focused && !compact) {
                Icon(
                    com.lumina.ui.components.home.OmarchyHomeIcons.Check,
                    localizedCurrentWindow,
                    Modifier.size(16.dp),
                    tint = colors.primary,
                )
            }
        }
        Box {
            IconButton(onClick = {
                options = true
            }, enabled = enabled) { Icon(com.lumina.ui.components.home.OmarchyHomeIcons.More, "Options for $title") }
            OmarchyDropdownMenu(options, { options = false }) {
                OmarchyDropdownMenuItem(text = { Text(stringResource(Res.string.ui_open_window_14fc93)) }, onClick = {
                    options = false
                    onSelect()
                })
                val displayTarget = LocalClientDisplayTarget.current
                // The client-sized output is experimental (features.virtualDisplayLab, default off).
                if (enabled && snapshot.supported && LocalVirtualDisplayLab.current) {
                    OmarchyDropdownMenuItem(text = { Text(stringResource(Res.string.ui_open_on_this_device_6229d5)) }, onClick = {
                        options = false
                        invoke(appModeAction(snapshot, window.address, displayTarget).scopedTo(snapshot))
                    })
                }
                if (abilities.move) {
                    snapshot.workspaces.filter { it.id > 0 && it.id != window.workspaceId }.forEach { workspace ->
                        OmarchyDropdownMenuItem(
                            text = { Text("Move to ${workspace.name.ifBlank { "Workspace ${workspace.id}" }}") },
                            trailingIcon = if (workspace.id in 1..9) {
                                {
                                    Text(
                                        workspace.id.toString(),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                options = false
                                onCommit(window.address, WindowDropTarget.Move(workspace.id))
                            },
                        )
                    }
                }
                if (abilities.windowState && window.workspaceId == activeWorkspace) {
                    OmarchyDropdownMenuItem(
                        text = { Text(stringResource(Res.string.ui_toggle_fullscreen_c13ff7)) },
                        trailingIcon = { Text("F", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant) },
                        onClick = {
                            options = false
                            onWindowState("fullscreen_window")
                        },
                    )
                    OmarchyDropdownMenuItem(
                        text = { Text(if (window.floating) "Tile window" else "Float window") },
                        trailingIcon = { Text("T", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant) },
                        onClick = {
                            options = false
                            onWindowState("floating_window")
                        },
                    )
                }
            }
        }
    }
}

/** A line icon for a Hyprland window class, matched loosely ("com.mitchellh.ghostty", "Alacritty", "code-oss"). */
internal fun windowAppIcon(app: String): androidx.compose.ui.graphics.vector.ImageVector {
    val icons = com.lumina.ui.components.home.OmarchyHomeIcons
    val name = app.lowercase()
    fun has(vararg keys: String) = keys.any { it in name }
    return when {
        has("ghostty", "alacritty", "kitty", "foot", "wezterm", "terminal", "konsole") -> icons.Terminal
        has("nvim", "neovim", "code", "zed", "idea", "jetbrains", "helix", "emacs") -> icons.Code
        has("chrom", "firefox", "brave", "zen", "librewolf", "vivaldi", "browser") -> icons.Globe
        has("nautilus", "thunar", "dolphin", "files", "yazi") -> icons.Folder
        has("signal", "discord", "slack", "telegram", "whatsapp", "element") -> icons.Chat
        has("obsidian", "typora", "notes", "libreoffice", "writer") -> icons.File
        else -> icons.Square
    }
}
