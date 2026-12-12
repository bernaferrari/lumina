package com.lumina.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.RemoteDisplay
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.stringResource

@Composable
fun LuminaDisplayPickerSheet(
    visible: Boolean,
    displays: List<RemoteDisplay>,
    selectedIndex: Int,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit,
) {
    val l10nShowing = stringResource(Res.string.common_showing)
    if (!visible || displays.isEmpty()) return
    LuminaToolSheet(title = stringResource(Res.string.ui_displays_98d152), onDismiss = onDismiss, maxPanelWidth = 440.dp) {
        LuminaChoiceGroup(Modifier.selectableGroup()) {
            displays.forEachIndexed { position, display ->
                if (position > 0) LuminaChoiceDivider()
                val selected = display.index == selectedIndex
                LuminaChoiceRow(
                    title = display.name,
                    detail = if (display.primary) {
                        stringResource(Res.string.sui_display_size_main, display.width, display.height)
                    } else {
                        stringResource(Res.string.sui_display_size, display.width, display.height)
                    },
                    icon = com.lumina.ui.components.home.OmarchyHomeIcons.Monitor,
                    onClick = {
                        onSelect(display.index)
                    },
                    modifier = Modifier.semantics { this.selected = selected },
                    trailing = if (selected) {
                        {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Check,
                                l10nShowing,
                                Modifier.size(LuminaIconSize.Small),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    } else {
                        null
                    },
                )
            }
        }
    }
}
