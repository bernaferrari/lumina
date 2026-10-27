package com.lumina.ui.components.session

/**
 * The name to show for a window's app. Hyprland reports Wayland app ids ("foot", "nvim",
 * "chrome-docs.example.org__-Default", "org.gnome.Nautilus"), which read like internals in a
 * window list. Known apps get their product name, browser web apps their site, reverse-DNS ids
 * their last part; anything else keeps the host's spelling, capitalised when it is all lower case.
 */
internal fun windowAppName(app: String): String {
    val id = app.trim()
    if (id.isEmpty()) return id
    knownApps[id.lowercase()]?.let { return it }
    webApp.matchEntire(id)?.let { match -> return match.groupValues[1].removePrefix("www.") }
    val last = if (reverseDns.matches(id)) id.substringAfterLast('.') else id
    knownApps[last.lowercase()]?.let { return it }
    val words = last.replace('_', ' ').replace('-', ' ').trim()
    return if (words == words.lowercase()) words.replaceFirstChar { it.uppercaseChar() } else words
}

/** "chrome-host__-Profile", "brave-host__path-Default", "msedge-host__-Default": the site. */
private val webApp = Regex("""(?:chrome|chromium|brave|msedge|vivaldi)-([^_]+)__.*""")

private val reverseDns = Regex("""[a-z][a-z0-9-]*(\.[A-Za-z0-9-]+){2,}""")

private val knownApps = mapOf(
    "foot" to "Foot",
    "footclient" to "Foot",
    "alacritty" to "Alacritty",
    "kitty" to "Kitty",
    "ghostty" to "Ghostty",
    "wezterm" to "WezTerm",
    "org.wezfurlong.wezterm" to "WezTerm",
    "nvim" to "Neovim",
    "neovim" to "Neovim",
    "chromium" to "Chromium",
    "google-chrome" to "Chrome",
    "firefox" to "Firefox",
    "brave-browser" to "Brave",
    "zen" to "Zen",
    "librewolf" to "LibreWolf",
    "code" to "Visual Studio Code",
    "code-oss" to "Code - OSS",
    "dev.zed.zed" to "Zed",
    "btop" to "btop",
    "nautilus" to "Files",
    "thunar" to "Thunar",
    "yazi" to "Yazi",
    "obsidian" to "Obsidian",
    "typora" to "Typora",
    "signal" to "Signal",
    "spotify" to "Spotify",
    "mpv" to "mpv",
    "imv" to "imv",
)
