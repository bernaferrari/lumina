package com.lumina.ui.components.session

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** Palette and pinned pads apply the same confirmation rule as the browsable menu. */
@Composable
internal fun CompanionMenuActionConfirmation(
    item: DesktopCompanionMenuItem,
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    onInvoke: (DesktopCompanionAction) -> Unit,
    onDismiss: () -> Unit,
) {
    // Revalidate the exact action against current metadata while the prompt is open.
    val action = CompanionMenuIndex(snapshot.menu).action(item.id)?.takeIf {
        enabled && it == item.action && !companionOperationBlocksAction(it, snapshot.operation)
    }
    OmarchyAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.menu_confirm_item, item.label)) },
        text = {
            Text(stringResource(if (action == null) Res.string.menu_action_unavailable else Res.string.menu_action_confirmation))
        },
        confirmButton = {
            OmarchyTextButton(
                enabled = action != null,
                onClick = {
                    onDismiss()
                    action?.let(onInvoke)
                },
            ) { Text(stringResource(Res.string.continue_label)) }
        },
        dismissButton = {
            OmarchyTextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) }
        },
    )
}
