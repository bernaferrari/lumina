package com.lumina.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal enum class WorkspaceMode(val id: String, val label: StringResource, val hint: StringResource) {
    Tiling("dwindle", Res.string.desktop_tiling, Res.string.desktop_tiling_hint),
    Scrolling("scrolling", Res.string.desktop_scrolling, Res.string.desktop_scrolling_hint),
    Floating("floating", Res.string.desktop_floating, Res.string.desktop_floating_hint),
}

@Composable
internal fun WorkspaceLayoutPicker(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    showWorkspace: Boolean = false,
) {
    if ("workspace_layout" !in snapshot.capabilities) return
    val workspace = snapshot.workspaces.firstOrNull { it.active && it.id > 0 } ?: return
    val current = WorkspaceMode.entries.firstOrNull { it.id == workspace.layout }
    val currentName = current?.let { stringResource(it.label) }
    val label = stringResource(Res.string.desktop_workspace_layout, workspace.id)
    var open by remember(snapshot.generation, workspace.id, enabled) { mutableStateOf(false) }
    Box(if (showWorkspace) Modifier.fillMaxWidth().padding(horizontal = 12.dp) else Modifier) {
        OmarchyTextButton(
            onClick = { open = true },
            enabled = enabled,
            modifier = (if (showWorkspace) Modifier.fillMaxWidth() else Modifier).semantics {
                contentDescription = label
                currentName?.let { stateDescription = it }
            },
        ) {
            if (showWorkspace) {
                Text(label, Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
            }
            if (currentName != null || !showWorkspace) {
                Text(currentName ?: stringResource(Res.string.desktop_layout))
            }
            Icon(OmarchyHomeIcons.ChevronDown, null, Modifier.size(LuminaIconSize.Small))
        }
        OmarchyDropdownMenu(open, { open = false }) {
            WorkspaceMode.entries.forEach { mode ->
                val isCurrent = mode == current
                OmarchyDropdownMenuItem(
                    text = {
                        Column(Modifier.widthIn(max = 240.dp).padding(vertical = 4.dp)) {
                            Text(stringResource(mode.label))
                            Text(stringResource(mode.hint), style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    trailingIcon = if (isCurrent) {
                        { Icon(OmarchyHomeIcons.Check, null, Modifier.size(LuminaIconSize.Small)) }
                    } else {
                        null
                    },
                    modifier = Modifier.semantics { selected = isCurrent },
                    onClick = {
                        open = false
                        invoke(DesktopCompanionAction("workspace_layout", "${workspace.id}@${mode.id}").scopedTo(snapshot))
                    },
                    enabled = enabled && !isCurrent,
                )
            }
        }
    }
}
