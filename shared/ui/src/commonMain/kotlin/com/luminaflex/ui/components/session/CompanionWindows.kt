package com.luminaflex.ui.components.session

import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.engine.protocol.DesktopCompanionWindow

/** Browsing follows the active workspace; an explicit search always spans the desktop. */
internal fun companionVisibleWindows(snapshot: DesktopCompanionSnapshot, query: String, showAll: Boolean): List<DesktopCompanionWindow> {
    val search = query.trim()
    val active = snapshot.workspaces.firstOrNull { it.active }?.id
    return snapshot.windows.filter { window ->
        if (search.isNotEmpty()) {
            listOf(window.title, window.app).any { it.contains(search, ignoreCase = true) }
        } else {
            showAll || active == null || window.workspaceId == active
        }
    }.sortedByDescending { it.focused }
}
