package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The phone's Waybar: one row that holds the whole Hyprland session, the way Omarchy's
 * bar does on the desktop. Menu at the left like Omarchy's start button, then the
 * workspace (tap to spread 1–n, swipe to step), then the focused window (tap for the
 * Windows panel, swipe to cycle). The keyboard floats at the bottom; the picture keeps the rest.
 */
@Composable
internal fun CompanionPhoneBar(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    accent: Color,
    fg: Color,
    onMenu: () -> Unit,
    onWorkspace: (Int) -> Unit,
    onWindows: () -> Unit,
    onCycleWindow: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** The picture's state when it isn't simply live (connecting, video off): replaces the window detail. */
    status: String? = null,
) {
    val l10nTapForAllWorkspaces = stringResource(Res.string.session_tap_for_all_workspaces_swipe_to)
    val l10nWorkspaceOf = stringResource(Res.string.sui_workspace_of)
    val l10nNextWorkspace = stringResource(Res.string.session_next_workspace)
    val l10nPreviousWorkspace = stringResource(Res.string.session_previous_workspace)
    val l10nOpenWindows = stringResource(Res.string.session_open_windows)
    val l10nWindows = stringResource(Res.string.session_windows)
    val l10nNoWindow = stringResource(Res.string.session_no_window)
    val l10nTapForWindows = stringResource(Res.string.session_tap_for_windows)
    val localizedOmarchyMenu = stringResource(Res.string.session_omarchy_menu)

    val workspaces = snapshot.workspaces.filter { it.id > 0 }.distinctBy { it.id }.sortedBy { it.id }
    val active = workspaces.firstOrNull { it.active }
    val focused = snapshot.windows.firstOrNull { it.focused }
    var spread by remember { mutableStateOf(false) }
    // A spread row folds itself back once it has done its job or been ignored.
    LaunchedEffect(spread, active?.id) {
        if (spread) {
            delay(4_000)
            spread = false
        }
    }
    val swipeThreshold = with(LocalDensity.current) { 36.dp.toPx() }
    Row(
        modifier.heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onMenu, enabled = enabled, modifier = Modifier.testTag("session-menu")) {
            Icon(OmarchyHomeIcons.Apps, localizedOmarchyMenu, Modifier.size(LuminaIconSize.Medium), tint = accent)
        }
        Box(Modifier.animateContentSize()) {
            if (spread) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    workspaces.forEach { workspace ->
                        WorkspaceCell(workspace.id.toString(), workspace.active, accent, fg, enabled) {
                            spread = false
                            if (!workspace.active) onWorkspace(workspace.id)
                        }
                    }
                }
            } else {
                val step = rememberUpdatedState { delta: Int -> adjacentWorkspace(snapshot, delta)?.let(onWorkspace) }
                val latestSnapshot = rememberUpdatedState(snapshot)
                // Where a swipe in progress would land, so the pill shows it before you let go.
                var preview by remember { mutableStateOf<Int?>(null) }
                WorkspacePill(
                    workspaces = workspaces.map { it.id },
                    shown = preview ?: active?.id,
                    previewing = preview != null,
                    accent = accent,
                    enabled = enabled,
                    modifier = Modifier
                        .pointerInput(enabled) {
                            if (!enabled) return@pointerInput
                            var travel = 0f
                            detectHorizontalDragGestures(
                                onDragStart = { travel = 0f },
                                onDragCancel = { preview = null },
                                onDragEnd = {
                                    preview = null
                                    if (kotlin.math.abs(travel) > swipeThreshold) step.value(if (travel < 0) 1 else -1)
                                },
                            ) { _, dx ->
                                travel += dx
                                preview = if (kotlin.math.abs(travel) > swipeThreshold) {
                                    adjacentWorkspace(latestSnapshot.value, if (travel < 0) 1 else -1)
                                } else {
                                    null
                                }
                            }
                        }
                        .semantics {
                            contentDescription = l10nWorkspaceOf.fill(active?.id ?: "", workspaces.size)
                            stateDescription = l10nTapForAllWorkspaces
                            customActions = listOf(
                                CustomAccessibilityAction(l10nNextWorkspace) {
                                    step.value(1)
                                    true
                                },
                                CustomAccessibilityAction(l10nPreviousWorkspace) {
                                    step.value(-1)
                                    true
                                },
                            )
                        },
                ) { spread = true }
            }
        }
        // The focused window, as Waybar's window module shows it.
        val cycle = rememberUpdatedState(onCycleWindow)
        Column(
            Modifier
                .weight(1f)
                .testTag("session-windows")
                .heightIn(min = 48.dp)
                .padding(start = 8.dp)
                .clickable(enabled = enabled, role = Role.Button, onClick = onWindows)
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    var travel = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { travel = 0f },
                        onDragEnd = {
                            if (kotlin.math.abs(travel) > swipeThreshold) cycle.value(if (travel < 0) 1 else -1)
                        },
                    ) { _, dx -> travel += dx }
                }
                .semantics(mergeDescendants = true) {
                    contentDescription = focused?.let { l10nOpenWindows.fill(it.title) } ?: l10nWindows
                },
            verticalArrangement = Arrangement.Center,
        ) {
            AnimatedContent(
                targetState = focused?.address,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "focused-window",
            ) { _ ->
                Column {
                    Text(
                        focused?.title?.ifBlank { windowAppName(focused.app) } ?: l10nNoWindow,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val count = snapshot.windows.count { it.workspaceId == active?.id }
                    val focusedApp = focused?.app?.let(::windowAppName)?.takeIf { it.isNotBlank() }
                    val onThisWorkspace = if (count > 1) {
                        pluralStringResource(Res.plurals.sui_windows_on_this_workspace, count, count)
                    } else {
                        null
                    }
                    if (status != null) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            // The status only shows when something isn't normal (connecting, video off,
                            // interrupted), so the dot stays neutral rather than a reassuring green.
                            Box(Modifier.size(6.dp).background(fg.copy(alpha = 0.6f), CircleShape))
                            Text(
                                status,
                                style = MaterialTheme.typography.labelSmall,
                                color = fg.copy(alpha = 0.8f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        Text(
                            if (focusedApp != null && onThisWorkspace != null) {
                                stringResource(Res.string.sui_value_pair, focusedApp, onThisWorkspace)
                            } else {
                                focusedApp ?: onThisWorkspace ?: l10nTapForWindows
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = fg.copy(alpha = 0.6f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.width(12.dp))
    }
}

/**
 * The folded workspace switcher: the current number over one tick per workspace, so a
 * swipe shows where you are and where you're going, like the bar's workspace row.
 */
@Composable
private fun WorkspacePill(
    workspaces: List<Int>,
    shown: Int?,
    previewing: Boolean,
    accent: Color,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onPrimary
    val ticks = workspaces.take(10)
    Column(
        modifier
            .heightIn(min = 40.dp)
            .widthIn(min = 40.dp)
            .background(accent, LuminaCorners.Pane)
            .clickable(enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        AnimatedContent(
            targetState = shown,
            transitionSpec = {
                val forward = (targetState ?: 0) > (initialState ?: 0)
                (slideInHorizontally { if (forward) it else -it } + fadeIn()) togetherWith
                    (slideOutHorizontally { if (forward) -it else it } + fadeOut())
            },
            label = "workspace-number",
        ) { id ->
            Text(
                id?.toString() ?: "–",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold, lineHeight = 16.sp),
                color = ink.copy(alpha = if (previewing) 0.75f else 1f),
            )
        }
        if (ticks.size > 1) {
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                ticks.forEach { id ->
                    val on = id == shown
                    val tick by animateColorAsState(ink.copy(alpha = if (on) 1f else 0.3f), label = "workspace-tick")
                    val width by animateDpAsState(if (on) 10.dp else 5.dp, label = "workspace-tick-width")
                    Box(Modifier.size(width = width, height = 3.dp).background(tick, LuminaCorners.Control))
                }
            }
        }
    }
}

@Composable
private fun WorkspaceCell(
    label: String,
    active: Boolean,
    accent: Color,
    fg: Color,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val l10nWorkspace = stringResource(Res.string.session_workspace)
    Box(
        modifier
            .size(44.dp)
            .semantics {
                selected = active
                contentDescription = l10nWorkspace.fill(label)
            }
            .background(if (active) accent else Color.Transparent, LuminaCorners.Pane)
            .border(1.dp, if (active) accent else fg.copy(alpha = 0.25f), LuminaCorners.Pane)
            .clickable(enabled = enabled, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
            color = if (active) MaterialTheme.colorScheme.onPrimary else fg,
        )
    }
}
