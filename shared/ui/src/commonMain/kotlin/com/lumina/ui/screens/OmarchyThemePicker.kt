package com.lumina.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import com.lumina.ui.theme.OmarchyWebsiteTheme
import com.lumina.ui.theme.defaultOmarchyWebsiteTheme
import com.lumina.ui.theme.isAutomaticAppearance
import com.lumina.ui.theme.omarchyWebsiteThemes
import com.lumina.ui.theme.rememberLocalOmarchyTheme
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun OmarchyThemePicker(
    selectedAccent: String,
    onAccentSelected: (String) -> Unit,
    onModeSelected: (String) -> Unit,
    selectedMode: String = "",
    localTheme: OmarchyWebsiteTheme? = rememberLocalOmarchyTheme(),
) {
    val l10nOmarchyThemes = stringResource(Res.string.screens_omarchy_themes)
    val l10nEachThemeSetsIts = stringResource(Res.string.screens_each_theme_sets_its_own_colors)
    val automatic = isAutomaticAppearance(selectedAccent, selectedMode)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        com.lumina.ui.components.settings.SettingsSectionHeader(l10nOmarchyThemes, l10nEachThemeSetsIts)
        BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
            val columns = if (maxWidth >= 560.dp) 3 else 2
            // Automatic leads the grid: it is the default, and on Omarchy it is "my theme".
            val cells: List<OmarchyWebsiteTheme?> = listOf(null) + omarchyWebsiteThemes
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                cells.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { theme ->
                            if (theme == null) {
                                AutomaticThemePreview(localTheme, automatic, Modifier.weight(1f)) {
                                    onAccentSelected("omarchy")
                                    onModeSelected("system")
                                }
                            } else {
                                ThemePreview(
                                    theme,
                                    !automatic && selectedAccent == "omarchy:${theme.id}",
                                    Modifier.weight(1f),
                                ) {
                                    onAccentSelected("omarchy:${theme.id}")
                                    onModeSelected(if (theme.dark) "dark" else "light")
                                }
                            }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

/**
 * The automatic appearance. With an Omarchy theme on this computer it previews that
 * theme and follows it; elsewhere it shows the light and dark pair it switches between.
 */
@Composable
private fun AutomaticThemePreview(localTheme: OmarchyWebsiteTheme?, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val l10nFollows = stringResource(Res.string.screens_follows)
    val l10nFollowsLightAndDark = stringResource(Res.string.screens_follows_light_and_dark_mode)
    val localizedCompanionDeckLayoutSelected = stringResource(Res.string.companion_deck_layout_selected)

    // On Omarchy this card is the computer's own theme; elsewhere it is the light and
    // dark pair the system's mode chooses between, shown side by side.
    val faces = localTheme?.let(::listOf) ?: listOf(defaultOmarchyWebsiteTheme(dark = true), defaultOmarchyWebsiteTheme(dark = false))
    val ground = faces.first()
    Surface(
        modifier = modifier.selectable(selected, role = Role.RadioButton, onClick = onClick)
            .semantics { stateDescription = localTheme?.let { l10nFollows.fill(it.name) } ?: l10nFollowsLightAndDark },
        shape = MaterialTheme.shapes.large,
        color = ground.background,
        contentColor = ground.foreground,
        border = BorderStroke(1.dp, if (selected) ground.accent else ground.foreground.copy(alpha = 0.22f)),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth().height(44.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                faces.forEach { face -> MiniWindow(face, Modifier.weight(1f).fillMaxHeight()) }
                Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                    if (selected) {
                        Icon(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Check,
                            contentDescription = localizedCompanionDeckLayoutSelected,
                            tint = ground.accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            // The previews say what it follows; the name stays short enough for any grid.
            Text(stringResource(Res.string.companion_deck_layout_auto), style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

/** A tiny window in [theme]'s colors: a sidebar block, an accent line and two text lines. */
@Composable
private fun MiniWindow(theme: OmarchyWebsiteTheme, modifier: Modifier) {
    Row(
        modifier.background(theme.background, RoundedCornerShape(3.dp))
            .border(1.dp, theme.foreground.copy(alpha = 0.18f), RoundedCornerShape(3.dp)).padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(Modifier.width(12.dp).fillMaxHeight().background(theme.accent.copy(alpha = 0.22f), RoundedCornerShape(2.dp)))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Box(Modifier.fillMaxWidth(0.7f).height(4.dp).background(theme.accent, RoundedCornerShape(2.dp)))
            Box(Modifier.fillMaxWidth().height(3.dp).background(theme.foreground.copy(alpha = 0.35f), RoundedCornerShape(2.dp)))
            Box(Modifier.fillMaxWidth(0.8f).height(3.dp).background(theme.foreground.copy(alpha = 0.2f), RoundedCornerShape(2.dp)))
        }
    }
}

@Composable
private fun ThemePreview(theme: OmarchyWebsiteTheme, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val localizedCompanionDeckLayoutSelected = stringResource(Res.string.companion_deck_layout_selected)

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
                            com.lumina.ui.components.home.OmarchyHomeIcons.Check,
                            contentDescription = localizedCompanionDeckLayoutSelected,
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
