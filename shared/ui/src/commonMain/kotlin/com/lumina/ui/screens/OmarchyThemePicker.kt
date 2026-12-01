package com.lumina.ui.screens

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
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
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                cells.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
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
 * theme and follows it; elsewhere its desktop is split corner to corner between the
 * light and dark pair it switches between.
 */
@Composable
private fun AutomaticThemePreview(localTheme: OmarchyWebsiteTheme?, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val l10nFollows = stringResource(Res.string.screens_follows)
    val l10nFollowsLightAndDark = stringResource(Res.string.screens_follows_light_and_dark_mode)
    val dark = localTheme ?: defaultOmarchyWebsiteTheme(dark = true)
    val light = localTheme ?: defaultOmarchyWebsiteTheme(dark = false)
    ThemeCard(
        ground = dark,
        name = stringResource(Res.string.aui_transport_label_auto),
        selected = selected,
        modifier = modifier.semantics { stateDescription = localTheme?.let { l10nFollows.fill(it.name) } ?: l10nFollowsLightAndDark },
        onClick = onClick,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            miniDesktop(dark)
            if (light != dark) {
                // The light half takes the lower-right corner, along the diagonal.
                val corner = Path().apply {
                    moveTo(size.width, 0f)
                    lineTo(size.width, size.height)
                    lineTo(0f, size.height)
                    close()
                }
                clipPath(corner) { miniDesktop(light) }
                drawLine(dark.foreground.copy(alpha = 0.35f), Offset(size.width, 0f), Offset(0f, size.height), 1.dp.toPx())
            }
        }
    }
}

@Composable
private fun ThemePreview(theme: OmarchyWebsiteTheme, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    ThemeCard(theme, theme.name, selected, modifier, onClick) {
        Canvas(Modifier.fillMaxSize()) { miniDesktop(theme) }
    }
}

/**
 * A theme as a small Hyprland desktop in its own colors: the desktop on top, its name below.
 * The chosen one wears the accent as a thicker ring and a check badge in the corner.
 */
@Composable
private fun ThemeCard(
    ground: OmarchyWebsiteTheme,
    name: String,
    selected: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
    desktop: @Composable () -> Unit,
) {
    val l10nSelected = stringResource(Res.string.settings_selected)
    val ring by animateDpAsState(if (selected) 2.5.dp else 1.dp, label = "themeRing")
    Box(modifier) {
        Surface(
            modifier = Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick),
            shape = MaterialTheme.shapes.large,
            color = ground.background,
            contentColor = ground.foreground,
            border = BorderStroke(ring, if (selected) ground.accent else ground.border),
        ) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.fillMaxWidth().height(78.dp).clip(LuminaCorners.Pane)) { desktop() }
                Text(
                    name,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) ground.accent else ground.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
        }
        if (selected) {
            Box(
                Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-6).dp).size(24.dp)
                    .background(ground.accent, CircleShape).border(2.dp, ground.background, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    com.lumina.ui.components.home.OmarchyHomeIcons.Check,
                    contentDescription = l10nSelected,
                    tint = ground.background,
                    modifier = Modifier.size(LuminaIconSize.Small),
                )
            }
        }
    }
}

/**
 * Hyprland in miniature: a Waybar with the first workspace lit, a master window with the
 * accent active border and a prompt, and two stacked windows beside it, all with gaps.
 */
private fun DrawScope.miniDesktop(theme: OmarchyWebsiteTheme) {
    val u = 1.dp.toPx()
    val w = size.width
    val h = size.height
    drawRect(theme.background)
    // The wallpaper: the accent glowing up from one corner, the selection color from the other.
    drawRect(
        Brush.radialGradient(
            listOf(theme.accent.copy(alpha = 0.55f), theme.accent.copy(alpha = 0f)),
            Offset(w * 0.85f, h * 1.05f),
            w * 0.85f,
        ),
    )
    drawRect(
        Brush.radialGradient(
            listOf(theme.selection.copy(alpha = 0.9f), theme.selection.copy(alpha = 0f)),
            Offset(0f, h * 0.2f),
            w * 0.6f,
        ),
    )
    // Waybar.
    val bar = 10 * u
    drawRect(theme.surface.copy(alpha = 0.92f), size = Size(w, bar))
    repeat(4) { i ->
        drawRoundRect(
            if (i == 0) theme.accent else theme.muted.copy(alpha = 0.45f),
            topLeft = Offset(5 * u + i * 9 * u, 3 * u),
            size = Size(if (i == 0) 10 * u else 6 * u, 4 * u),
            cornerRadius = CornerRadius(2 * u),
        )
    }
    drawRoundRect(theme.muted.copy(alpha = 0.7f), Offset(w / 2 - 7 * u, 4 * u), Size(14 * u, 2 * u), CornerRadius(u))
    drawCircle(theme.muted.copy(alpha = 0.7f), 1.6f * u, Offset(w - 7 * u, 5 * u))
    // Tiled windows with gaps.
    val gap = 5 * u
    val top = bar + gap
    val bottom = h - gap
    val masterW = (w - 3 * gap) * 0.56f
    val radius = CornerRadius(3.5f * u)
    val master = Rect(gap, top, gap + masterW, bottom)
    drawRoundRect(theme.raised.copy(alpha = 0.9f), master.topLeft, master.size, radius)
    drawRoundRect(theme.accent, master.topLeft, master.size, radius, style = Stroke(1.5f * u))
    // A prompt: the chevron in the accent, then a command and two lines of output.
    val px = master.left + 5 * u
    val py = master.top + 6 * u
    drawLine(theme.accent, Offset(px, py), Offset(px + 2.5f * u, py + 2.5f * u), 1.2f * u, StrokeCap.Round)
    drawLine(theme.accent, Offset(px + 2.5f * u, py + 2.5f * u), Offset(px, py + 5 * u), 1.2f * u, StrokeCap.Round)
    drawRoundRect(theme.foreground.copy(alpha = 0.8f), Offset(px + 5 * u, py + 1.5f * u), Size(masterW * 0.42f, 2 * u), CornerRadius(u))
    listOf(0.7f to 0.4f, 0.5f to 0.28f).forEachIndexed { i, (length, alpha) ->
        drawRoundRect(
            theme.foreground.copy(alpha = alpha),
            Offset(px, py + (9 + i * 5) * u),
            Size((masterW - 10 * u) * length, 2 * u),
            CornerRadius(u),
        )
    }
    // The stack: a window with a picture in the selection color, and one with text.
    val stackLeft = master.right + gap
    val stackW = w - gap - stackLeft
    val stackH = (bottom - top - gap) / 2
    listOf(top, top + stackH + gap).forEachIndexed { i, y ->
        drawRoundRect(theme.raised.copy(alpha = 0.9f), Offset(stackLeft, y), Size(stackW, stackH), radius)
        drawRoundRect(theme.border, Offset(stackLeft, y), Size(stackW, stackH), radius, style = Stroke(u))
        if (i == 0) {
            drawRoundRect(theme.selection, Offset(stackLeft + 4 * u, y + 4 * u), Size(stackW - 8 * u, stackH - 8 * u), CornerRadius(2 * u))
            drawCircle(theme.accent.copy(alpha = 0.8f), 2.5f * u, Offset(stackLeft + stackW - 9 * u, y + 8 * u))
        } else {
            drawRoundRect(
                theme.foreground.copy(alpha = 0.4f),
                Offset(stackLeft + 4 * u, y + 5 * u),
                Size((stackW - 8 * u) * 0.8f, 2 * u),
                CornerRadius(u),
            )
            drawRoundRect(
                theme.foreground.copy(alpha = 0.25f),
                Offset(stackLeft + 4 * u, y + 10 * u),
                Size((stackW - 8 * u) * 0.55f, 2 * u),
                CornerRadius(u),
            )
        }
    }
}
