package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** Selection always reflects host state; accepted sends never optimistically relabel the layout. */
@Composable
internal fun WorkspaceLayoutPicker(snapshot: DesktopCompanionSnapshot, enabled: Boolean, invoke: (DesktopCompanionAction) -> Unit) {
    val workspace = snapshot.workspaces.firstOrNull { it.active && it.id > 0 } ?: return
    val modes = listOf(
        "dwindle" to Res.string.desktop_tiling,
        "scrolling" to Res.string.desktop_scrolling,
        "floating" to Res.string.desktop_floating,
    )
    var open by remember { mutableStateOf(false) }
    Box {
        OmarchyTextButton(onClick = { open = true }, enabled = enabled) {
            Text(stringResource(modes.firstOrNull { it.first == workspace.layout }?.second ?: Res.string.desktop_layout))
        }
        OmarchyDropdownMenu(open, { open = false }) {
            modes.forEach { (mode, label) ->
                OmarchyDropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                    open = false
                    invoke(DesktopCompanionAction("workspace_layout", "${workspace.id}@$mode").scopedTo(snapshot))
                }, enabled = enabled && workspace.layout != mode)
            }
        }
    }
}
