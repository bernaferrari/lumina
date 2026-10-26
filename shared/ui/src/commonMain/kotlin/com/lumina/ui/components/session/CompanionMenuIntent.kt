package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.ui.text.fill

/** Host-validated desktop apps and terminal agents rank ahead of setup and installation actions. */
internal fun companionMenuSearchPriority(action: DesktopCompanionAction?): Int = when {
    action?.type != "menu_action" -> 1
    action.target?.substringAfterLast("app:", "")?.let { digest ->
        digest.length == 32 && digest.all { it in '0'..'9' || it in 'a'..'f' }
    } == true -> 0
    isTerminalAgentLaunch(action) -> 0
    action.target?.startsWith("install.") == true -> 2
    else -> 1
}

internal fun isTerminalAgentLaunch(action: DesktopCompanionAction?): Boolean =
    action?.type == "menu_action" && action.target?.contains(".app.agent:") == true

internal fun companionMenuActionLabel(item: DesktopCompanionMenuItem, installItem: String, defaultAgentItem: String): String = when {
    item.action?.type == "menu_action" && item.action?.target?.startsWith("setup.default.agent.") == true ->
        defaultAgentItem.fill(item.label)
    companionMenuSearchPriority(item.action) == 2 -> installItem.fill(item.label)
    else -> item.label
}
