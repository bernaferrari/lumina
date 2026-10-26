package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.ui.text.fill

/** The host's installed-app IDs end in an opaque app digest, including linked menu rows. */
internal fun companionMenuSearchPriority(action: DesktopCompanionAction?): Int = when {
    action?.type != "menu_action" -> 1
    action.target?.substringAfterLast("app:", "")?.let { digest ->
        digest.length == 32 && digest.all { it in '0'..'9' || it in 'a'..'f' }
    } == true -> 0
    action.target?.startsWith("install.") == true -> 2
    else -> 1
}

internal fun companionMenuActionLabel(item: DesktopCompanionMenuItem, installItem: String): String =
    if (companionMenuSearchPriority(item.action) == 2) installItem.fill(item.label) else item.label
