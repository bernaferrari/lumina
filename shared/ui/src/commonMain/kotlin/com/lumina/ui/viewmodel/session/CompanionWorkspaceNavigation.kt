package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot

/** Resolve against the same declared slots the viewer shows, including empty workspaces. */
internal fun DesktopCompanionAction.withWorkspaceTarget(snapshot: DesktopCompanionSnapshot?): DesktopCompanionAction {
    val direction = when {
        type == "workspace_next" || (type == "shortcut" && target == "semantic:workspace_next") -> 1
        type == "workspace_previous" || (type == "shortcut" && target == "semantic:workspace_previous") -> -1
        else -> return this
    }
    val workspaces = snapshot?.workspaces.orEmpty()
    val active = workspaces.firstOrNull { it.active }?.id ?: return this
    val monitor = workspaces.firstOrNull { it.id == active }?.monitor
    val ids = workspaces.filter { it.id > 0 && (monitor == null || it.monitor == monitor) }.map { it.id }.distinct().sorted()
    val index = ids.indexOf(active)
    if (index < 0 || ids.isEmpty()) return this
    val destination = ids[(index + direction + ids.size) % ids.size]
    return copy(type = "workspace", target = destination.toString())
}
