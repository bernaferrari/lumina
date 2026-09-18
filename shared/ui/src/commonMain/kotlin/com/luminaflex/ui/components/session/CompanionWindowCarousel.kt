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
            HorizontalPager(state = pager, pageSize = PageSize.Fixed(80.dp),
                contentPadding = PaddingValues(horizontal = ((maxWidth - 80.dp) / 2).coerceAtLeast(0.dp)), pageSpacing = 8.dp,
                flingBehavior = PagerDefaults.flingBehavior(pager, pagerSnapDistance = PagerSnapDistance.atMost(5)),
                key = { windows[it].address }, modifier = Modifier.fillMaxWidth().height(100.dp)) { page ->
                val window = windows[page]
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Surface(onClick = {
                        if (pager.settledPage == page) { if (enabled) invoke(DesktopCompanionAction("focus_window", window.address)) }
                        else scope.launch { pager.animateScrollToPage(page) }
                    }, enabled = enabled, shape = CircleShape,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = .04f),
                        border = BorderStroke(1.5.dp, if (pager.currentPage == page) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = .3f)),
                        modifier = Modifier.size(60.dp).semantics { stateDescription = if (window.focused) "Focused window" else "Tap to focus window" }) {
                        Box(Modifier.padding(12.dp), contentAlignment = Alignment.Center) { WindowStoryIcon(window, Modifier.size(30.dp)) }
                    }
                    Text(window.app.ifBlank { "App" }, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
