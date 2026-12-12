package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.*
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs

/** The filmstrip is the selection model: browse locally, focus once after snapping. */
@Composable
internal fun CompanionDesktopPage(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    preview: DesktopCompanionPreview? = null,
    previewLoading: Boolean = false,
    onPreview: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val l10nShow = stringResource(Res.string.session_show)
    val l10nApp = stringResource(Res.string.session_app)
    val localizedWindowCarouselSwipeToSwitchWindows = stringResource(Res.string.ui_window_carousel_swipe_to_switch_windows_23373d)

    val active = snapshot.workspaces.firstOrNull { it.active }
    val windows = snapshot.windows.filter {
        active == null || it.workspaceId == active.id
    }.distinctBy { it.address }.sortedBy { it.address }
    // Only actual host images are cached, never synthetic thumbnails or another window's image.
    val previews = remember { mutableStateMapOf<String, ImageBitmap>() }
    LaunchedEffect(preview) {
        val address = preview?.windowAddress
        val asset = preview?.asset
        if (address != null && asset != null) {
            decodeCompanionPreview(asset)?.let { bitmap ->
                previews.remove(address)
                if (previews.size >= 8) previews.remove(previews.keys.first())
                previews[address] = bitmap
            }
        }
    }
    LaunchedEffect(snapshot.windows.map { it.address }) {
        previews.keys.filter { address -> snapshot.windows.none { it.address == address } }.forEach(previews::remove)
    }
    val focusedAddress = snapshot.windows.firstOrNull { it.focused }?.address
    LaunchedEffect(focusedAddress, "focused_preview" in snapshot.capabilities) {
        if (focusedAddress != null && "focused_preview" in snapshot.capabilities) onPreview()
    }
    if (windows.isEmpty()) {
        Box(modifier.fillMaxWidth().heightIn(min = 200.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(Res.string.ui_no_open_windows_in_this_workspace_6f4412))
        }
        WorkspacePicker(snapshot, enabled, invoke)
        return
    }
    key(active?.id, windows.map { it.address }) {
        val pager = rememberPagerState(initialPage = windows.indexOfFirst { it.focused }.coerceAtLeast(0), pageCount = { windows.size })
        val scope = rememberCoroutineScope()
        val latestEnabled by rememberUpdatedState(enabled)
        val latestInvoke by rememberUpdatedState(invoke)
        val latestWindows by rememberUpdatedState(windows)
        val selected = windows[pager.currentPage.coerceIn(windows.indices)]
        // First composition is observational. Polling host titles/focus must not restart this collector.
        LaunchedEffect(pager) {
            snapshotFlow { pager.settledPage }.distinctUntilChanged().drop(1).collect { page ->
                latestWindows.getOrNull(page)?.let { window ->
                    if (latestEnabled && !window.focused) latestInvoke(DesktopCompanionAction("focus_window", window.address))
                }
            }
        }
        BoxWithConstraints(modifier.fillMaxSize()) {
            val bounded = constraints.hasBoundedHeight
            val landscape = bounded && maxWidth > maxHeight
            val stage: @Composable (Modifier) -> Unit = { stageModifier ->
                WindowStoryStage(
                    selected,
                    previews[selected.address],
                    previewLoading && selected.focused,
                    "focused_preview" in snapshot.capabilities,
                    stageModifier,
                )
            }
            val dock: @Composable (Modifier) -> Unit = { dockModifier ->
                Column(dockModifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { WorkspacePicker(snapshot, enabled, invoke) }
                        WindowStoryActions(selected, snapshot, enabled, invoke, onPreview)
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val pageWidth = 80.dp
                        HorizontalPager(
                            state = pager,
                            pageSize = PageSize.Fixed(pageWidth),
                            contentPadding = PaddingValues(horizontal = ((maxWidth - pageWidth) / 2).coerceAtLeast(0.dp)),
                            pageSpacing = 8.dp,
                            flingBehavior = PagerDefaults.flingBehavior(pager, pagerSnapDistance = PagerSnapDistance.atMost(5)),
                            key = { windows[it].address },
                            modifier = Modifier.fillMaxWidth().height(100.dp).semantics {
                                contentDescription =
                                    localizedWindowCarouselSwipeToSwitchWindows
                            },
                        ) { page ->
                            val window = windows[page]
                            val distance = abs((pager.currentPage - page) + pager.currentPageOffsetFraction).coerceIn(0f, 1f)
                            Column(
                                Modifier.fillMaxWidth().graphicsLayer {
                                    scaleX = 1f - distance * .12f
                                    scaleY = scaleX
                                },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Surface(
                                    onClick = {
                                        if (pager.settledPage == page && !pager.isScrollInProgress) {
                                            if (enabled && !window.focused) invoke(DesktopCompanionAction("focus_window", window.address))
                                        } else {
                                            scope.launch { pager.animateScrollToPage(page) }
                                        }
                                    },
                                    shape = LuminaCorners.Control,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .06f),
                                    border = BorderStroke(
                                        1.5.dp,
                                        if (pager.currentPage ==
                                            page
                                        ) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = .3f)
                                        },
                                    ),
                                    modifier = Modifier.size(60.dp).semantics {
                                        contentDescription = l10nShow.fill(windowAppName(window.app), window.title)
                                        this.selected = pager.currentPage == page
                                    },
                                ) {
                                    Box(Modifier.padding(10.dp), contentAlignment = Alignment.Center) {
                                        WindowStoryIcon(window, Modifier.size(32.dp))
                                    }
                                }
                                Text(
                                    window.app.ifBlank {
                                        l10nApp
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
            if (landscape) {
                Row(
                    Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    stage(Modifier.weight(1f).fillMaxHeight())
                    dock(Modifier.width(240.dp))
                }
            } else {
                Column(
                    Modifier.fillMaxWidth().then(if (bounded) Modifier.fillMaxHeight() else Modifier),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    stage(if (bounded) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth().height(320.dp))
                    dock(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun WindowStoryStage(
    window: DesktopCompanionWindow,
    image: ImageBitmap?,
    loading: Boolean,
    canPreview: Boolean,
    modifier: Modifier,
) {
    val l10nPreviewOf = stringResource(Res.string.session_preview_of)
    val l10nLoadingPreview = stringResource(Res.string.session_loading_preview)
    val l10nWaitingForWindowPreview = stringResource(Res.string.session_waiting_for_window_preview)
    val l10nPreviewUnavailable = stringResource(Res.string.session_preview_unavailable)
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier.weight(1f).fillMaxWidth().clip(LuminaCorners.Pane).background(colors.onSurface.copy(alpha = .035f)),
            contentAlignment = Alignment.Center,
        ) {
            if (image != null) {
                Image(image, l10nPreviewOf.fill(windowAppName(window.app)), Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(24.dp),
                ) {
                    WindowStoryIcon(window, Modifier.size(40.dp))
                    Text(
                        if (loading) {
                            l10nLoadingPreview
                        } else if (canPreview) {
                            l10nWaitingForWindowPreview
                        } else {
                            l10nPreviewUnavailable
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            if (loading) LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth())
        }
        Text(
            window.title.ifBlank {
                windowAppName(window.app)
            },
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
internal fun WindowStoryIcon(window: DesktopCompanionWindow, modifier: Modifier) {
    val icon = remember(window.icon) { window.icon?.let { decodeCompanionIcon(it.dataBase64, it.mimeType, it.width, it.height) } }
    if (icon != null) {
        Image(icon, null, modifier, contentScale = ContentScale.Fit)
    } else {
        Icon(
            when {
                window.app.contains(
                    "foot",
                    true,
                ) ||
                    window.app.contains("terminal", true) -> com.lumina.ui.components.home.OmarchyHomeIcons.Terminal
                window.app.contains(
                    "chrom",
                    true,
                ) ||
                    window.app.contains("firefox", true) -> com.lumina.ui.components.home.OmarchyHomeIcons.Globe
                window.app.contains("code", true) -> com.lumina.ui.components.home.OmarchyHomeIcons.Code
                else -> com.lumina.ui.components.home.OmarchyHomeIcons.Apps
            },
            null,
            modifier,
            tint = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun WorkspacePicker(snapshot: DesktopCompanionSnapshot, enabled: Boolean, invoke: (DesktopCompanionAction) -> Unit) {
    val l10nWorkspaces = stringResource(Res.string.session_workspaces)
    var expanded by remember { mutableStateOf(false) }
    val active = snapshot.workspaces.firstOrNull { it.active }
    Box {
        OmarchyTextButton(onClick = { expanded = true }) {
            Text(active?.let { workspaceLabel(it) } ?: l10nWorkspaces, style = MaterialTheme.typography.labelMedium)
            Icon(com.lumina.ui.components.home.OmarchyHomeIcons.ChevronDown, null, Modifier.size(LuminaIconSize.Medium))
        }
        OmarchyDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            snapshot.workspaces.distinctBy { it.id }.forEach { workspace ->
                OmarchyDropdownMenuItem(
                    text = { Text(workspaceLabel(workspace)) },
                    enabled = enabled || workspace.active,
                    onClick = {
                        expanded = false
                        if (enabled &&
                            !workspace.active
                        ) {
                            invoke(DesktopCompanionAction("workspace", workspace.id.toString()))
                        }
                    },
                )
            }
        }
    }
}

/** "Workspace 3", or "3 · Code" for a named one; [inSentence] gives the mid-sentence form ("Move to workspace 3"). */
@Composable
private fun workspaceLabel(workspace: DesktopCompanionWorkspace, inSentence: Boolean = false): String = if (workspace.name.isBlank() ||
    workspace.name == workspace.id.toString()
) {
    stringResource(if (inSentence) Res.string.sui_workspace_lowercase else Res.string.session_workspace, workspace.id)
} else {
    stringResource(Res.string.sui_workspace_number_name, workspace.id, workspace.name)
}

@Composable
private fun WindowStoryActions(
    window: DesktopCompanionWindow,
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    onPreview: () -> Unit,
) {
    val l10nMoveTo = stringResource(Res.string.session_move_to)
    val localizedWindowActions = stringResource(Res.string.ui_window_actions_fe0e3a)

    var expanded by remember(window.address) { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(com.lumina.ui.components.home.OmarchyHomeIcons.More, localizedWindowActions) }
        OmarchyDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            OmarchyDropdownMenuItem(text = {
                Text(stringResource(Res.string.ui_refresh_preview_5b529a))
            }, enabled = window.focused && "focused_preview" in snapshot.capabilities, onClick = {
                expanded =
                    false
                onPreview()
            })
            if (window.focused) {
                listOf(
                    "semantic:fullscreen" to stringResource(Res.string.sui_fullscreen),
                    "semantic:floating" to stringResource(
                        if (window.floating) Res.string.session_tile_window else Res.string.session_float_window,
                    ),
                ).forEach { (id, label) ->
                    OmarchyDropdownMenuItem(
                        text = { Text(label) },
                        enabled = companionQuickAction(snapshot, enabled, id) != null,
                        onClick = {
                            expanded = false
                            companionQuickAction(snapshot, enabled, id)?.let(invoke)
                        },
                    )
                }
            }
            if ("move_window_to_workspace" in
                snapshot.capabilities
            ) {
                snapshot.workspaces.filter { it.id > 0 && it.id != window.workspaceId }.distinctBy { it.id }.forEach { destination ->
                    OmarchyDropdownMenuItem(
                        text = {
                            Text(l10nMoveTo.fill(workspaceLabel(destination, inSentence = true)))
                        },
                        enabled = enabled,
                        onClick = {
                            expanded = false
                            companionMoveAction(snapshot, enabled, window.address, destination.id)?.let(invoke)
                        },
                    )
                }
            }
        }
    }
}
