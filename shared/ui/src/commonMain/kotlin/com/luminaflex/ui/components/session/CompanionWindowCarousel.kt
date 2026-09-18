package com.luminaflex.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.abs
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.engine.protocol.DesktopCompanionWindow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun carouselWindows(snapshot: DesktopCompanionSnapshot): List<DesktopCompanionWindow> {
    val active = snapshot.workspaces.firstOrNull { it.active }
    return snapshot.windows.filter { active == null || it.workspaceId == active.id }
        .distinctBy { it.address }
        .sortedWith(compareBy<DesktopCompanionWindow> { it.x ?: Int.MAX_VALUE }.thenBy { it.y ?: Int.MAX_VALUE })
}

internal fun carouselDirection(snapshot: DesktopCompanionSnapshot, enabled: Boolean, right: Boolean): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported || snapshot.windows.none { it.focused }) return null
    val id = "semantic:focus_${if (right) "right" else "left"}"
    return snapshot.shortcuts.firstOrNull { it.id == id }?.let { DesktopCompanionAction("shortcut", it.id) }
}

/** Square window tiles; a user fling focuses once, host updates never echo input. */
@Composable
internal fun CompanionWindowCarousel(snapshot: DesktopCompanionSnapshot, enabled: Boolean, invoke: (DesktopCompanionAction) -> Unit) {
    val windows = carouselWindows(snapshot)
    if (windows.isEmpty()) {
        Box(Modifier.fillMaxWidth().height(72.dp), contentAlignment = Alignment.Center) {
            Text("No open windows", style = MaterialTheme.typography.bodySmall)
        }
        return
    }
    val band = carouselViewportBand(windows, snapshot.workspaceViewport)
    val anchor = carouselAnchor(windows, band)
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(84.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { carouselDirection(snapshot, enabled, false)?.let(invoke) },
            enabled = carouselDirection(snapshot, enabled, false) != null) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "Focus window left")
        }
        key(windows.map { it.address }) {
            val pager = rememberPagerState(initialPage = anchor.page, initialPageOffsetFraction = anchor.offset, pageCount = { windows.size })
            val scope = rememberCoroutineScope()
            val dragging by pager.interactionSource.collectIsDraggedAsState()
            val latestWindows by rememberUpdatedState(windows)
            val latestEnabled by rememberUpdatedState(enabled)
            val latestInvoke by rememberUpdatedState(invoke)
            var requestedAddress by remember { mutableStateOf<String?>(null) }
            var userScroll by remember { mutableStateOf(false) }
            val focusedAddress = windows.firstOrNull { it.focused }?.address
            // Allow the action response to arrive before a periodic old snapshot
            // can pull the carousel back. Failed requests eventually resync.
            LaunchedEffect(requestedAddress) {
                if (requestedAddress != null) { delay(2000); requestedAddress = null }
            }
            LaunchedEffect(focusedAddress, requestedAddress, pager.isScrollInProgress, anchor) {
                if (focusedAddress == requestedAddress) requestedAddress = null
                if (!pager.isScrollInProgress && !userScroll && requestedAddress == null) {
                    if (pager.currentPage != anchor.page || abs(pager.currentPageOffsetFraction - anchor.offset) > .02f) {
                        pager.animateScrollToPage(anchor.page, anchor.offset)
                    }
                }
            }
            LaunchedEffect(pager) {
                snapshotFlow { Triple(dragging, pager.isScrollInProgress, pager.settledPage) }.collect { (dragged, scrolling, page) ->
                    if (dragged) userScroll = true
                    if (!dragged && !scrolling && userScroll) {
                        userScroll = false
                        latestWindows.getOrNull(page)?.let { window ->
                            if (latestEnabled && !window.focused) {
                                requestedAddress = window.address
                                latestInvoke(DesktopCompanionAction("focus_window", window.address))
                            }
                        }
                    }
                }
            }
            BoxWithConstraints(Modifier.weight(1f)) {
                HorizontalPager(state = pager, pageSize = PageSize.Fixed(56.dp),
                    contentPadding = PaddingValues(horizontal = ((maxWidth - 56.dp) / 2).coerceAtLeast(0.dp)), pageSpacing = 10.dp,
                    userScrollEnabled = enabled,
                    flingBehavior = PagerDefaults.flingBehavior(pager, pagerSnapDistance = PagerSnapDistance.atMost(5)),
                    key = { windows[it].address }, modifier = Modifier.fillMaxWidth().height(72.dp).drawBehind {
                        band?.let { visible ->
                            val origin = (size.width - CarouselTileSize.dp.toPx()) / 2f -
                                (pager.currentPage + pager.currentPageOffsetFraction) * CarouselTileStride.dp.toPx()
                            val x = origin + visible.left.dp.toPx() - 4.dp.toPx()
                            val width = (visible.right - visible.left).dp.toPx() + 8.dp.toPx()
                            val top = Offset(x, 2.dp.toPx())
                            val extent = Size(width, size.height - 4.dp.toPx())
                            drawRoundRect(colors.primary.copy(alpha = .045f), top, extent, CornerRadius(8.dp.toPx()))
                            drawRoundRect(colors.onSurface.copy(alpha = .32f), top, extent, CornerRadius(8.dp.toPx()), style = Stroke(1.dp.toPx()))
                        }
                    }) { page ->
                    val window = windows[page]
                    val centered = window.focused
                    Surface(onClick = {
                        requestedAddress = window.address
                        invoke(DesktopCompanionAction("focus_window", window.address))
                        scope.launch { pager.animateScrollToPage(page) }
                    }, enabled = enabled, shape = RoundedCornerShape(6.dp),
                        color = if (centered) colors.primary.copy(alpha = .12f) else colors.onSurface.copy(alpha = .035f),
                        border = BorderStroke(1.dp, if (centered) colors.primary.copy(alpha = .7f) else colors.outlineVariant.copy(alpha = .5f)),
                        modifier = Modifier.size(56.dp).semantics {
                            contentDescription = "${companionWindowLabel(window)}: ${window.title}"
                            selected = window.focused
                            stateDescription = if (window.focused) "Focused window" else if (window.address in band?.addresses.orEmpty()) "On screen" else "Off screen; tap to focus"
                        }) {
                        Box(Modifier.padding(12.dp), contentAlignment = Alignment.Center) {
                            if (window.icon != null) WindowStoryIcon(window, Modifier.size(28.dp))
                            else Text(companionWindowLabel(window).take(1), style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
                        }
                    }
                }
            }
        }
        IconButton(onClick = { carouselDirection(snapshot, enabled, true)?.let(invoke) },
            enabled = carouselDirection(snapshot, enabled, true) != null) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Focus window right")
        }
    }
}

internal fun companionQuickAction(snapshot: DesktopCompanionSnapshot, enabled: Boolean, id: String): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported || snapshot.windows.none { it.focused }) return null
    if (id !in setOf("semantic:fullscreen", "semantic:floating")) return null
    return snapshot.shortcuts.firstOrNull { it.id == id }?.let { DesktopCompanionAction("shortcut", it.id) }
}

/** Human-readable labels without leaking reverse-domain IDs into the dock. */
internal fun companionWindowLabel(window: com.luminaflex.engine.protocol.DesktopCompanionWindow): String {
    val app = window.app.trim()
    return when (app.lowercase()) {
        "foot", "footclient", "alacritty", "kitty" -> "Terminal"
        "org.omarchy.agent" -> "Omarchy"
        "grok-next-alpha" -> "Grok"
        else -> {
            val label = app.substringAfterLast('.').split('-', '_').filter { it.isNotBlank() }
                .joinToString(" ") { it.replaceFirstChar { char -> char.uppercase() } }
            if (app.endsWith("-Default", ignoreCase = true)) {
                window.title.substringAfterLast(" - ").trim().ifBlank { label }
            } else label.ifBlank { "Application" }
        }
    }
}
