package com.lumina.ui.components.session

import com.lumina.engine.protocol.*

/** [name] is the host's workspace name, or null when it has none (the UI then says "Workspace 3"). */
internal data class WindowPickerGroup(val workspaceId: Int, val name: String?, val windows: List<DesktopCompanionWindow>)

/** Metadata and focus updates never move a row under the user's finger. */
internal fun stableWindowOrder(previous: List<String>, windows: List<DesktopCompanionWindow>): List<String> {
    val available = windows.map { it.address }.toSet()
    return previous.filter { it in available } + windows.distinctBy { it.address }
        .filter { it.address !in previous }
        .sortedWith(
            compareBy<DesktopCompanionWindow> { it.workspaceId }.thenBy { it.x ?: Int.MAX_VALUE }
                .thenBy { it.y ?: Int.MAX_VALUE }.thenBy { it.address },
        )
        .map { it.address }
}

internal fun windowPickerGroups(snapshot: DesktopCompanionSnapshot, order: List<String>, query: String): List<WindowPickerGroup> {
    val windows = snapshot.windows.distinctBy { it.address }.associateBy { it.address }
    val workspaces = snapshot.workspaces.distinctBy { it.id }
    val ids = workspaces.map { it.id } + windows.values.map { it.workspaceId }.distinct().filter { id -> workspaces.none { it.id == id } }
    val terms = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return ids.mapNotNull { id ->
        val workspace = workspaces.firstOrNull { it.id == id }
        val name = workspace?.name?.takeIf { it.isNotBlank() }
        val matches = order.mapNotNull(windows::get).filter { window ->
            window.workspaceId == id &&
                terms.all { term ->
                    listOfNotNull(window.title, window.app, name, id.toString()).any { it.contains(term, ignoreCase = true) }
                }
        }
        // Known workspaces stay listed when they are empty (RVW-S): the snapshot's
        // workspace row is what says a workspace exists. A search hides one only
        // when it matches neither its windows nor the workspace itself.
        val workspaceItselfMatches = workspace != null &&
            terms.all { term -> listOfNotNull(name, id.toString()).any { it.contains(term, ignoreCase = true) } }
        if (matches.isEmpty() && !workspaceItselfMatches) null else WindowPickerGroup(id, name, matches)
    }
}

internal fun windowFocusAction(snapshot: DesktopCompanionSnapshot, address: String, enabled: Boolean): DesktopCompanionAction? =
    if (!enabled || !snapshot.supported || snapshot.windows.none { it.address == address }) {
        null
    } else {
        DesktopCompanionAction(
            if (snapshot.windows.first {
                    it.address == address
                }.minimized
            ) {
                "restore_window"
            } else {
                "focus_window"
            },
            address,
        ).scopedTo(snapshot)
    }

/** The work strip moves through windows in this workspace, never through compositor directions. */
internal fun adjacentWindowAction(
    snapshot: DesktopCompanionSnapshot,
    order: List<String>,
    step: Int,
    enabled: Boolean,
): DesktopCompanionAction? {
    val workspace =
        snapshot.workspaces.firstOrNull { it.active }?.id ?: snapshot.windows.firstOrNull { it.focused }?.workspaceId ?: return null
    val windows = order.mapNotNull { id -> snapshot.windows.firstOrNull { it.address == id && it.workspaceId == workspace } }
    val current = windows.indexOfFirst { it.focused }
    if (current < 0) return null
    val target = windows.getOrNull(current + step) ?: return null
    return windowFocusAction(snapshot, target.address, enabled)
}
