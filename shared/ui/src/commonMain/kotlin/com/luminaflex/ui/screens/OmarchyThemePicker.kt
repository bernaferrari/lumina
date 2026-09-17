package com.luminaflex.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.theme.OmarchyWebsiteTheme
import com.luminaflex.ui.theme.omarchyWebsiteThemes

@Composable
internal fun OmarchyThemePicker(
    selectedAccent: String,
    onAccentSelected: (String) -> Unit,
    onModeSelected: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Omarchy themes", style = MaterialTheme.typography.titleSmall)
        Text(
            "A whole new atmosphere. Colors, surfaces, and controls change together.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(omarchyWebsiteThemes, key = { it.id }) { theme ->
                OmarchyWebsiteThemeRow(
                    theme = theme,
                    selected = selectedAccent == "omarchy:${theme.id}",
                    onClick = {
                        onAccentSelected("omarchy:${theme.id}")
                        onModeSelected(if (theme.dark) "dark" else "light")
                    },
                )
            }
        }
    }
}

@Composable
private fun OmarchyWebsiteThemeRow(theme: OmarchyWebsiteTheme, selected: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .width(210.dp)
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics {
                role = Role.RadioButton
                contentDescription = "${theme.name} theme"
                stateDescription = if (selected) "Selected" else "Not selected"
            },
        shape = RectangleShape,
        color = theme.background,
        contentColor = theme.foreground,
        border = androidx.compose.foundation.BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) theme.accent else theme.foreground.copy(alpha = 0.25f),
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PalettePreview(theme)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(theme.name, style = MaterialTheme.typography.labelLarge)
                Text(if (theme.dark) "Dark" else "Light", style = MaterialTheme.typography.labelSmall, color = theme.foreground.copy(alpha = 0.72f))
            }
            if (selected) androidx.compose.material3.Icon(Icons.Rounded.Check, contentDescription = null, tint = theme.accent, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun PalettePreview(theme: OmarchyWebsiteTheme) {
    Row(Modifier.size(width = 34.dp, height = 24.dp).border(1.dp, theme.foreground.copy(alpha = 0.28f))) {
        Box(Modifier.weight(1f).fillMaxHeight().background(theme.background))
        Box(Modifier.weight(1f).fillMaxHeight().background(theme.accent))
        Box(Modifier.weight(1f).fillMaxHeight().background(theme.foreground))
    }
}
