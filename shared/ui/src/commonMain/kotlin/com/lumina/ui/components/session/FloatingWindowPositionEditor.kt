package com.lumina.ui.components.session

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun FloatingWindowPositionEditor(window: DesktopCompanionWindow, dismiss: () -> Unit, move: (String) -> Unit) {
    var x by remember(window.address) { mutableStateOf(window.x?.toString().orEmpty()) }
    var y by remember(window.address) { mutableStateOf(window.y?.toString().orEmpty()) }
    val horizontal = x.toIntOrNull()?.takeIf { it in -32768..32768 }
    val vertical = y.toIntOrNull()?.takeIf { it in -32768..32768 }
    LuminaConnectionDialog(title = stringResource(Res.string.desktop_position), onDismiss = dismiss, footer = {
        OmarchyButton(enabled = horizontal != null && vertical != null, onClick = {
            if (horizontal != null && vertical != null) move("${window.address}@$horizontal,$vertical")
        }) { Text(stringResource(Res.string.desktop_position_apply)) }
    }) {
        ConnectionFormField(
            value = x,
            onValueChange = { x = it },
            label = stringResource(Res.string.desktop_position_x),
            isError =
            horizontal == null,
        )
        ConnectionFormField(
            value = y,
            onValueChange = { y = it },
            label = stringResource(Res.string.desktop_position_y),
            isError =
            vertical == null,
        )
    }
}
