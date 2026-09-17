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

/** Browsing is local; only an explicit tap changes the host's focused window. */
@Composable
internal fun CompanionWindowCarousel(snapshot: DesktopCompanionSnapshot, enabled: Boolean, invoke: (DesktopCompanionAction) -> Unit) {
    val active = snapshot.workspaces.firstOrNull { it.active }
    val windows = snapshot.windows.filter { active == null || it.workspaceId == active.id }.distinctBy { it.address }.sortedBy { it.address }
    if (windows.isEmpty()) {
        Text("No windows here yet", style = MaterialTheme.typography.titleMedium)
        return
    }
    // Preserve browsing across polling/title updates; reset safely if membership changes.
    key(windows.map { it.address }) {
        val pager = rememberPagerState(initialPage = windows.indexOfFirst { it.focused }.coerceAtLeast(0), pageCount = { windows.size })
        val focusedIndex = windows.indexOfFirst { it.focused }
        LaunchedEffect(windows.firstOrNull { it.focused }?.address) {
            if (!pager.isScrollInProgress && focusedIndex >= 0) pager.animateScrollToPage(focusedIndex)
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            HorizontalPager(state = pager, contentPadding = PaddingValues(horizontal = 12.dp), pageSpacing = 8.dp, key = { windows[it].address }) { page ->
                val window = windows[page]
                Surface(
                    onClick = { invoke(DesktopCompanionAction("focus_window", window.address)) },
                    enabled = enabled,
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.035f),
                    border = BorderStroke(1.dp, if (window.focused) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp).semantics { stateDescription = if (window.focused) "Focused window" else "Tap to focus window" },
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val icon = remember(window.icon) {
                            window.icon?.let { asset ->
                                decodeCompanionIcon(asset.dataBase64, asset.mimeType, asset.width, asset.height)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            if (icon != null) {
                                Image(icon, contentDescription = null, modifier = Modifier.size(28.dp), contentScale = ContentScale.Fit)
                            } else {
                                Icon(Icons.Rounded.DesktopWindows, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                            }
                            Text(window.app.ifBlank { "Application" }, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (window.focused) Text("Active", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        Text(window.title.ifBlank { window.app }, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Text("${pager.currentPage + 1} of ${windows.size} · swipe to browse, tap to focus", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 12.dp))
        }
    }
}

internal fun companionQuickAction(snapshot: DesktopCompanionSnapshot, enabled: Boolean, id: String): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported || snapshot.windows.none { it.focused }) return null
    if (id !in setOf("semantic:fullscreen", "semantic:floating")) return null
    return snapshot.shortcuts.firstOrNull { it.id == id }?.let { DesktopCompanionAction("shortcut", it.id) }
}
