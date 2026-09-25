package com.luminaflex.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.theme.OmarchyWebsiteTheme
import com.luminaflex.ui.theme.omarchyWebsiteThemes

@Composable
internal fun OmarchyThemePicker(selectedAccent: String, onAccentSelected: (String) -> Unit, onModeSelected: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        com.luminaflex.ui.components.settings.SettingsSectionHeader("Omarchy themes", "Each theme sets its own colors and mode.")
        BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
            val columns = if (maxWidth >= 560.dp) 3 else 2
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                omarchyWebsiteThemes.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { theme ->
                            ThemePreview(
                                theme,
                                selectedAccent == "omarchy:${theme.id}",
                                Modifier.weight(1f),
                            ) {
                                onAccentSelected("omarchy:${theme.id}")
                                onModeSelected(if (theme.dark) "dark" else "light")
                            }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemePreview(theme: OmarchyWebsiteTheme, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        modifier = modifier.selectable(selected, role = Role.RadioButton, onClick = onClick),
        shape = MaterialTheme.shapes.large,
        color = theme.background,
        contentColor = theme.foreground,
        border = BorderStroke(1.dp, if (selected) theme.accent else theme.foreground.copy(alpha = 0.22f)),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth().height(44.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.width(26.dp).fillMaxHeight().background(theme.accent.copy(alpha = 0.18f), RoundedCornerShape(3.dp)))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.fillMaxWidth(0.7f).height(5.dp).background(theme.accent, RoundedCornerShape(2.dp)))
                    Box(Modifier.fillMaxWidth().height(4.dp).background(theme.foreground.copy(alpha = 0.35f), RoundedCornerShape(2.dp)))
                    Box(Modifier.fillMaxWidth(0.8f).height(4.dp).background(theme.foreground.copy(alpha = 0.2f), RoundedCornerShape(2.dp)))
                }
                Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                    if (selected) {
                        Icon(
                            Icons.Rounded.Check,
                            contentDescription = "Selected",
                            tint = theme.accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            Text(theme.name, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
