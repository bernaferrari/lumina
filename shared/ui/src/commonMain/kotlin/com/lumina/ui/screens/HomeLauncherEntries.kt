package com.lumina.ui.screens

import androidx.compose.runtime.Composable
import com.lumina.ui.components.home.ComputerSearchEntry
import com.lumina.ui.components.home.LauncherKind
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.platform.shareThisDeviceLabel
import com.lumina.ui.res.*
import com.lumina.ui.theme.isAutomaticAppearance
import com.lumina.ui.theme.omarchyWebsiteThemes
import org.jetbrains.compose.resources.stringResource

/** What the launcher can do besides connecting: the home screen's own actions. */
@Composable
internal fun homeLauncherActions(onAdd: () -> Unit, onShare: (() -> Unit)?, onSettings: () -> Unit): List<ComputerSearchEntry> {
    val addTitle = stringResource(Res.string.aui_launcher_add_computer)
    val addDetail = stringResource(Res.string.aui_launcher_add_computer_detail)
    val shareTitle = stringResource(shareThisDeviceLabel())
    val shareDetail = stringResource(Res.string.aui_launcher_share_detail)
    val settingsTitle = stringResource(Res.string.aui_launcher_settings)
    val settingsDetail = stringResource(Res.string.aui_launcher_settings_detail)
    return listOfNotNull(
        ComputerSearchEntry(
            "action:add",
            addTitle,
            addDetail,
            LauncherKind.Action,
            OmarchyHomeIcons.Add,
            onConnect = onAdd,
        ),
        onShare?.let { share ->
            ComputerSearchEntry(
                "action:share",
                shareTitle,
                shareDetail,
                LauncherKind.Action,
                OmarchyHomeIcons.Upload,
                onConnect = share,
            )
        },
        ComputerSearchEntry(
            "action:settings",
            settingsTitle,
            settingsDetail,
            LauncherKind.Action,
            OmarchyHomeIcons.Settings,
            onConnect = onSettings,
        ),
    )
}

/** Every Omarchy theme, plus Automatic; choosing one applies it at once, like `omarchy-theme-set`. */
@Composable
internal fun homeLauncherThemes(accent: String, mode: String, apply: (accent: String, mode: String) -> Unit): List<ComputerSearchEntry> {
    val automaticTitle = stringResource(Res.string.aui_launcher_theme_automatic)
    val automaticDetail = stringResource(Res.string.aui_launcher_theme_automatic_detail)
    val darkTheme = stringResource(Res.string.aui_launcher_dark_theme)
    val lightTheme = stringResource(Res.string.aui_launcher_light_theme)
    return listOf(
        ComputerSearchEntry(
            "theme:automatic",
            automaticTitle,
            automaticDetail,
            LauncherKind.Theme,
            OmarchyHomeIcons.Theme,
            current = isAutomaticAppearance(accent, mode),
        ) { apply("omarchy", "system") },
    ) + omarchyWebsiteThemes.map { theme ->
        ComputerSearchEntry(
            "theme:${theme.id}",
            theme.name,
            if (theme.dark) darkTheme else lightTheme,
            LauncherKind.Theme,
            swatch = theme,
            current = accent == "omarchy:${theme.id}" && !isAutomaticAppearance(accent, mode),
        ) { apply("omarchy:${theme.id}", if (theme.dark) "dark" else "light") }
    }
}
