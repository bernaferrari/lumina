package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot

/** Direct workspace selection uses the host-validated workspace action. */
internal fun companionWorkspaceTargetAction(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    workspaceId: Int,
): DesktopCompanionAction? = if (enabled && snapshot.supported && workspaceId > 0) {
    DesktopCompanionAction("workspace", workspaceId.toString())
} else {
    null
}
