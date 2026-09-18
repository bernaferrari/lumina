package com.luminaflex.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot

/** Compact, snapping window selection. A fling sends one action after settling. */
@Composable
internal fun CompanionWindowCarousel(snapshot: DesktopCompanionSnapshot, enabled: Boolean, invoke: (DesktopCompanionAction) -> Unit) {
    val active = snapshot.workspaces.firstOrNull { it.active }
    val windows = snapshot.windows.filter { active == null || it.workspaceId == active.id }.distinctBy { it.address }.sortedBy { it.address }
    if (windows.isEmpty()) {
        Text("No open windows", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
        return
    }
    key(windows.map { it.address }) {
        val pager = rememberPagerState(initialPage = windows.indexOfFirst { it.focused }.coerceAtLeast(0), pageCount = { windows.size })
        val scope = rememberCoroutineScope()
        val latestWindows by rememberUpdatedState(windows)
        val latestEnabled by rememberUpdatedState(enabled)
        val latestInvoke by rememberUpdatedState(invoke)
        LaunchedEffect(pager) {
            snapshotFlow { pager.settledPage }.drop(1).collect { page ->
                latestWindows.getOrNull(page)?.let { window ->
                    if (latestEnabled && !window.focused) latestInvoke(DesktopCompanionAction("focus_window", window.address))
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            HorizontalPager(state = pager, pageSize = PageSize.Fixed(156.dp),
                contentPadding = PaddingValues(horizontal = ((maxWidth - 156.dp) / 2).coerceAtLeast(0.dp)), pageSpacing = 8.dp,
                flingBehavior = PagerDefaults.flingBehavior(pager, pagerSnapDistance = PagerSnapDistance.atMost(5)),
                key = { windows[it].address }, modifier = Modifier.fillMaxWidth().height(64.dp)) { page ->
                val window = windows[page]
                Column(Modifier.fillMaxWidth().graphicsLayer {
                    val distance = abs((pager.currentPage - page) + pager.currentPageOffsetFraction).coerceIn(0f, 1f)
                    scaleX = 1f - distance * .08f
                    scaleY = scaleX
                    alpha = 1f - distance * .3f
                }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Surface(onClick = {
                        if (pager.settledPage == page) { if (enabled) invoke(DesktopCompanionAction("focus_window", window.address)) }
                        else scope.launch { pager.animateScrollToPage(page) }
                    }, enabled = enabled, shape = RoundedCornerShape(8.dp),
                        color = if (pager.currentPage == page) MaterialTheme.colorScheme.primary.copy(alpha = .14f) else MaterialTheme.colorScheme.surface,
                        border = if (pager.currentPage == page) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = .5f)) else null,
                        modifier = Modifier.fillMaxWidth().height(52.dp).semantics { stateDescription = if (window.focused) "Focused window" else "Tap to focus window" }) {
                        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (window.icon != null) WindowStoryIcon(window, Modifier.size(24.dp))
                            else Text(companionWindowLabel(window).take(1), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.width(24.dp))
                            Text(companionWindowLabel(window), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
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
