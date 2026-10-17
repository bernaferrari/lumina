package com.lumina.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.lumina.ui.components.home.ComputerSearchEntry
import com.lumina.ui.components.home.LauncherKind
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.platform.shareThisDeviceLabel
import com.lumina.ui.res.*
import com.lumina.ui.theme.isAutomaticAppearance
import com.lumina.ui.theme.omarchyWebsiteThemes

/** What the launcher can do besides connecting: the home screen's own actions. */
internal fun homeLauncherActions(onAdd: () -> Unit, onShare: (() -> Unit)?, onSettings: () -> Unit): List<ComputerSearchEntry> =
    listOfNotNull(
        ComputerSearchEntry(
            "action:add",
            "Add computer",
            "Nearby, by address, or set one up",
            LauncherKind.Action,
            OmarchyHomeIcons.Add,
            onConnect = onAdd,
        ),
        onShare?.let { share ->
            ComputerSearchEntry(
                "action:share",
                shareThisDeviceLabel(),
                "Let another device connect here",
                LauncherKind.Action,
                OmarchyHomeIcons.Upload,
                onConnect = share,
            )
        },
        ComputerSearchEntry(
            "action:settings",
            "Settings",
            "Appearance, connections, picture and privacy",
            LauncherKind.Action,
            OmarchyHomeIcons.Settings,
            onConnect = onSettings,
        ),
    )

/** Every Omarchy theme, plus Automatic; choosing one applies it at once, like `omarchy-theme-set`. */
internal fun homeLauncherThemes(accent: String, mode: String, apply: (accent: String, mode: String) -> Unit): List<ComputerSearchEntry> =
    listOf(
        ComputerSearchEntry(
            "theme:automatic",
            "Automatic",
            "Theme that follows this computer",
            LauncherKind.Theme,
            OmarchyHomeIcons.Theme,
            current = isAutomaticAppearance(accent, mode),
        ) { apply("omarchy", "system") },
    ) + omarchyWebsiteThemes.map { theme ->
        ComputerSearchEntry(
            "theme:${theme.id}",
            theme.name,
            if (theme.dark) "Dark theme" else "Light theme",
            LauncherKind.Theme,
            swatch = theme,
            current = accent == "omarchy:${theme.id}" && !isAutomaticAppearance(accent, mode),
        ) { apply("omarchy:${theme.id}", if (theme.dark) "dark" else "light") }
    }
