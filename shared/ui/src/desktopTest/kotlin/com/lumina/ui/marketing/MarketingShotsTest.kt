package com.lumina.ui.marketing

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.CompanionFavoriteSource
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostOnlineStatus
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.VncMachine
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionKeybind
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionShortcut
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionTheme
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.components.LuminaOmarchyBackdrop
import com.lumina.ui.components.home.LuminaHomeBar
import com.lumina.ui.components.home.OmarchyHome
import com.lumina.ui.components.home.VncMachineRow
import com.lumina.ui.components.home.computerGroupRow
import com.lumina.ui.components.home.computerGroupRowPosition
import com.lumina.ui.components.session.NativeDeckVideo
import com.lumina.ui.components.session.SessionControlDeck
import com.lumina.ui.res.Res
import com.lumina.ui.res.common_qr_code
import com.lumina.ui.res.fine_arrange
import com.lumina.ui.res.common_keyboard
import com.lumina.ui.res.session_notifications_2
import com.lumina.ui.res.session_omarchy_menu
import com.lumina.ui.res.session_open_windows
import com.lumina.ui.res.session_search_windows_and_actions
import com.lumina.ui.res.session_trackpad
import com.lumina.ui.res.session_use_lumina_s_keyboard
import com.lumina.ui.res.session_windows
import com.lumina.ui.res.sui_notifications_count
import com.lumina.ui.res.sui_workspace_of
import com.lumina.ui.res.ui_capture_share_3da814
import com.lumina.ui.res.ui_pinned_f93121
import com.lumina.ui.res.ui_pointer_bc5de0
import com.lumina.ui.res.ui_view_69bd4e
import com.lumina.ui.res.common_more
import com.lumina.ui.screens.OmarchyThemePicker
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.theme.omarchyWebsiteThemes
import java.io.File
import kotlin.test.Test

/**
 * Renders the production composables with fixture data for the launch video in
 * `docs/videos/lumina-launch`. Does nothing unless `LUMINA_MARKETING_SHOTS` names an
 * output directory; `LUMINA_MARKETING_DESKTOPS` supplies the remote-screen PNGs
 * (`desktop-<theme>.png`) drawn inside the session. Run through
 * `docs/videos/lumina-launch/scripts/capture.sh` so a UI change can re-record the video.
 */
@OptIn(ExperimentalComposeUiApi::class)
class MarketingShotsTest {
    private val out = System.getenv("LUMINA_MARKETING_SHOTS")?.let(::File)
    private val desktops = System.getenv("LUMINA_MARKETING_DESKTOPS")?.let(::File)
    private val scale = 2f
    private var landingScreen: File? = null

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasLabel(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true ||
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true

    private fun ImageComposeScene.click(label: String) {
        nodes().first { it.hasLabel(label) && it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }

    private fun ImageComposeScene.type(text: String) {
        nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
            .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
        settle()
    }

    private var clock = 0L
    private fun ImageComposeScene.settle() {
        // Let enter animations finish so every shot is a resting frame.
        repeat(40) {
            Snapshot.sendApplyNotifications()
            clock += 50_000_000L
            render(clock).close()
        }
    }

    private fun shot(
        name: String,
        width: Int,
        height: Int,
        theme: String = "tokyo-night",
        actions: ImageComposeScene.() -> Unit = {},
        content: @Composable () -> Unit,
    ) {
        val dir = out ?: return
        dir.mkdirs()
        // Phone-sized shots render the phone layout, as they would on a phone.
        com.lumina.ui.platform.desktopTouchPreview = width < 600
        val scene = ImageComposeScene((width * scale).toInt(), (height * scale).toInt(), Density(scale)) {
            LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:$theme")!!.colorScheme()) { content() }
        }
        try {
            scene.settle()
            scene.actions()
            clock += 1_000_000_000L
            File(dir, "$name.png").writeBytes(scene.render(clock).encodeToData()!!.bytes)
        } finally {
            scene.close()
            com.lumina.ui.platform.desktopTouchPreview = false
        }
    }

    private fun desktop(theme: String, workspace: Int = 1): ImageBitmap? {
        val file = (landingScreen ?: desktops?.let { File(it, "desktop-$theme-$workspace.png") })
            ?.takeIf { it.exists() } ?: return null
        return org.jetbrains.skia.Image.makeFromEncoded(file.readBytes()).toComposeImageBitmap()
    }

    private fun snapshot(theme: String, activeWorkspace: Int = 1): DesktopCompanionSnapshot {
        val t = omarchyWebsiteTheme("omarchy:$theme")!!
        fun window(address: String, title: String, app: String, workspace: Int, focused: Boolean, x: Int, y: Int, w: Int, h: Int) =
            DesktopCompanionWindow(address, title, app, workspace, focused, x = x, y = y, width = w, height = h)
        fun hex(c: androidx.compose.ui.graphics.Color) = "#%06X".format(c.value.toLong().ushr(32).toInt() and 0xFFFFFF)
        val result = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            message = "${t.name} · Hyprland",
            theme = DesktopCompanionTheme(
                name = t.name,
                background = hex(t.background),
                foreground = hex(t.foreground),
                accent = hex(t.accent),
            ),
            workspaces = listOf(
                DesktopCompanionWorkspace(1, "1", active = activeWorkspace == 1, windows = 3),
                DesktopCompanionWorkspace(2, "2", active = activeWorkspace == 2, windows = 2),
                DesktopCompanionWorkspace(3, "3", active = activeWorkspace == 3, windows = 1),
                DesktopCompanionWorkspace(4, "4", active = activeWorkspace == 4, windows = 1),
            ),
            windows = listOf(
                window("0x01", "hyprland.rs — nvim", "nvim", 1, activeWorkspace == 1, 10, 40, 1010, 1030),
                window("0x02", "btop", "Alacritty", 1, false, 1030, 40, 880, 510),
                window("0x03", "~ — fastfetch", "Alacritty", 1, false, 1030, 560, 880, 510),
                window("0x04", "Omarchy — Chromium", "chromium", 2, activeWorkspace == 2, 10, 40, 1260, 1030),
                window("0x05", "Spotify", "Spotify", 2, false, 1280, 40, 630, 1030),
                window("0x06", "Signal", "Signal", 3, activeWorkspace == 3, 10, 40, 1900, 1030),
                window("0x07", "Obsidian", "obsidian", 4, activeWorkspace == 4, 10, 40, 1900, 1030),
            ),
            shortcuts = listOf(
                DesktopCompanionShortcut("semantic:fullscreen", "Fullscreen", "Super + F"),
                DesktopCompanionShortcut("semantic:floating", "Toggle floating", "Super + T"),
                DesktopCompanionShortcut("focus_left", "Focus left", "Super + ←"),
                DesktopCompanionShortcut("focus_right", "Focus right", "Super + →"),
            ),
            keybinds = listOf(
                DesktopCompanionKeybind(listOf("SUPER"), "RETURN", "Terminal"),
                DesktopCompanionKeybind(listOf("SUPER"), "SPACE", "Launch apps"),
                DesktopCompanionKeybind(listOf("SUPER", "ALT"), "SPACE", "Omarchy menu"),
                DesktopCompanionKeybind(listOf("SUPER", "SHIFT"), "B", "Browser"),
                DesktopCompanionKeybind(listOf("SUPER"), "W", "Close window"),
            ),
            menu = listOf(
                DesktopCompanionMenuItem("omarchy:style", label = "Style"),
                DesktopCompanionMenuItem("omarchy:style:theme", "omarchy:style", "Theme"),
            ) + omarchyWebsiteThemes.take(12).map {
                DesktopCompanionMenuItem(
                    "omarchy:style:theme:${it.id}",
                    "omarchy:style:theme",
                    it.name,
                    action = DesktopCompanionAction("theme", it.id),
                )
            } + listOf(
                DesktopCompanionMenuItem("omarchy:trigger", label = "Trigger"),
                DesktopCompanionMenuItem("omarchy:trigger:toggle", "omarchy:trigger", "Toggle"),
                DesktopCompanionMenuItem(
                    "omarchy:trigger:toggle:nightlight",
                    "omarchy:trigger:toggle",
                    "Nightlight",
                    action = DesktopCompanionAction("menu_action", "trigger.toggle.nightlight"),
                ),
            ),
            capabilities = listOf("move_window_to_workspace", "remote_navigation"),
            videoEnabled = true,
        )
        return if (landingScreen == null) {
            result
        } else {
            result.copy(
                workspaces = listOf(DesktopCompanionWorkspace(1, "1", active = true, windows = 1)),
                windows = listOf(window("0x01", "Lumina — README", "foot", 1, true, 0, 0, 1920, 1080)),
            )
        }
    }

    /** Current phone UI with a genuine streamed desktop frame, never the HTML desktop fixture. */
    @Test fun landingPhonePreviews() {
        val source = System.getenv("LUMINA_LANDING_SCREEN")?.let(::File) ?: return
        require(source.isFile) { "LUMINA_LANDING_SCREEN must be a captured remote screen" }
        landingScreen = source
        try {
            shot("phone-session", 390, 844, "gruvbox") { Deck("gruvbox") }
            shot("phone-windows", 390, 844, "gruvbox", actions = {
                click(l10n(Res.string.session_open_windows, "Lumina — README"))
            }) { Deck("gruvbox") }
            shot("phone-keyboard", 390, 844, "gruvbox", actions = {
                click(l10n(Res.string.common_keyboard))
            }) { Deck("gruvbox") }
        } finally {
            landingScreen = null
        }
    }

    @Composable
    private fun Deck(
        theme: String,
        workspace: Int = 1,
        pinned: Boolean = false,
        tweak: (DesktopCompanionSnapshot) -> DesktopCompanionSnapshot = { it },
    ) {
        val picture = desktop(theme, workspace)
        val scheme = MaterialTheme.colorScheme
        SessionControlDeck(
            visible = true,
            fullScreen = true,
            hostName = "omarchy",
            hostId = "omarchy",
            snapshot = tweak(snapshot(theme, workspace)),
            loading = false,
            errorMessage = null,
            watchOnly = false,
            onRefresh = {},
            onDismiss = {},
            onDisconnect = {},
            onInvokeAction = {},
            sessionInputAvailable = true,
            favorites = listOf(
                CompanionFavorite(CompanionFavoriteSource.SHORTCUT, "semantic:fullscreen", "Fullscreen"),
                CompanionFavorite(CompanionFavoriteSource.MENU, "omarchy:trigger:toggle:nightlight", "Nightlight"),
            ),
            windowsPinned = pinned,
            sessionColorScheme = scheme,
            nativeVideo = NativeDeckVideo(
                enabled = true,
                changing = false,
                live = true,
                connected = true,
                error = null,
                width = 1920,
                height = 1080,
                touchMode = false,
                audioSupported = true,
                audioEnabled = true,
                onEnabledChange = {},
                onTouchModeChange = {},
                onFit = {},
                onToggleAudio = {},
                surface = {
                    if (picture != null) {
                        Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    }
                },
            ),
        )
    }

    @Composable
    private fun Home(width: Int) {
        val desktopLayout = width >= 840
        LuminaOmarchyBackdrop {
            Column(Modifier.fillMaxSize()) {
                LuminaHomeBar(onShare = {}, onOpenSettings = {}, compact = width < 600)
                Box(Modifier.weight(1f).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    OmarchyHome(
                        hosts = listOf(
                            RemoteHost(
                                "omarchy",
                                "omarchy",
                                Platform.LINUX,
                                presence = HostPresence(discoverySighting = DiscoverySighting.MDNS),
                            ),
                            RemoteHost(
                                "framework",
                                "Framework 13",
                                Platform.LINUX,
                                presence = HostPresence(discoverySighting = DiscoverySighting.MDNS),
                            ),
                            RemoteHost("studio", "Mac Studio", Platform.MACOS),
                            RemoteHost("gaming", "Gaming PC", Platform.WINDOWS),
                        ),
                        onAdd = {},
                        onConnect = {},
                        onSearch = {},
                        reachability = mapOf(
                            "studio" to HostOnlineStatus("studio", online = true, lastSeenEpochMs = null),
                            "gaming" to
                                HostOnlineStatus("gaming", online = false, lastSeenEpochMs = System.currentTimeMillis() - 3 * 3_600_000L),
                        ),
                        otherComputerCount = 1,
                        otherComputers = { offset, count ->
                            item(key = "vnc-pi") {
                                Box(Modifier.fillMaxWidth().computerGroupRow(computerGroupRowPosition(offset, count))) {
                                    VncMachineRow(
                                        VncMachine(id = "pi", name = "Raspberry Pi", host = "192.168.1.42"),
                                        onConnect = {},
                                        onWake = null,
                                        onEdit = {},
                                        onRemove = {},
                                        desktopLayout = desktopLayout,
                                    )
                                }
                            }
                        },
                        desktopLayout = desktopLayout,
                        modifier = Modifier.widthIn(max = if (desktopLayout) 880.dp else 640.dp),
                    )
                }
            }
        }
    }

    @Test fun home() {
        for (theme in omarchyWebsiteThemes) shot("home-${theme.id}", 1440, 900, theme.id) { Home(1440) }
        shot("phone-home", 390, 844) { Home(390) }
    }

    @Test fun deck() {
        shot("deck-live", 1440, 900) { Deck("tokyo-night") }
        shot("deck-ws2", 1440, 900) { Deck("tokyo-night", workspace = 2) }
        shot("deck-windows", 1440, 900) { Deck("tokyo-night", pinned = true) }
        shot("deck-windows-loose", 1440, 900, actions = { click(l10n(Res.string.session_windows)) }) { Deck("tokyo-night") }
        shot("deck-palette", 1440, 900, actions = { click(l10n(Res.string.session_search_windows_and_actions)) }) { Deck("tokyo-night") }
        shot("deck-palette-theme", 1440, 900, actions = {
            click(l10n(Res.string.session_search_windows_and_actions))
            type("theme")
        }) { Deck("tokyo-night") }
        shot("deck-tools", 1440, 900, actions = { click(l10n(Res.string.session_omarchy_menu)) }) { Deck("tokyo-night") }
        shot("deck-more", 1440, 900, actions = { click(l10n(Res.string.common_more)) }) { Deck("tokyo-night") }
        shot("deck-omarchy-menu", 1440, 900, actions = { click(l10n(Res.string.session_omarchy_menu)) }) { Deck("tokyo-night") }
        shot("deck-tools-folder", 1440, 900, actions = {
            click(l10n(Res.string.session_omarchy_menu))
            click("Style")
        }) { Deck("tokyo-night") }
        shot("deck-tools-controls", 1440, 900, actions = {
            click(l10n(Res.string.session_omarchy_menu))
            click(l10n(Res.string.ui_pinned_f93121))
        }) { Deck("tokyo-night") }
        // Every theme, so the website can show the session in whichever one a visitor picks.
        for (theme in omarchyWebsiteThemes.map { it.id }) {
            shot("deck-live-$theme", 1440, 900, theme) { Deck(theme) }
            shot("deck-windows-$theme", 1440, 900, theme) { Deck(theme, pinned = true) }
            shot("deck-palette-theme-$theme", 1440, 900, theme, actions = {
                click(l10n(Res.string.session_search_windows_and_actions))
                type("theme")
            }) { Deck(theme) }
        }
        shot("phone-deck", 390, 844) { Deck("tokyo-night") }
        shot("phone-deck-windows", 390, 844, actions = {
            click(l10n(Res.string.session_open_windows, "hyprland.rs — nvim"))
        }) { Deck("tokyo-night") }
        shot("phone-deck-spread", 390, 844, actions = { click(l10n(Res.string.sui_workspace_of, "1", "4")) }) { Deck("tokyo-night") }
        shot("phone-deck-ws2", 390, 844) { Deck("tokyo-night", workspace = 2) }
        shot("phone-deck-keyboard", 390, 844, actions = { click(l10n(Res.string.common_keyboard)) }) { Deck("tokyo-night") }
        shot("phone-deck-trackpad", 390, 844, actions = { click(l10n(Res.string.session_trackpad)) }) { Deck("tokyo-night") }
        shot("phone-deck-luminakeys", 390, 844, actions = {
            click(l10n(Res.string.common_keyboard))
            click(l10n(Res.string.session_use_lumina_s_keyboard))
        }) { Deck("tokyo-night") }
    }

    /** Every remaining session surface, for design review (not used by the video). */
    @Test fun reviewDeck() {
        if (System.getenv("LUMINA_REVIEW_DECK") == null) return
        val notes: (DesktopCompanionSnapshot) -> DesktopCompanionSnapshot = {
            it.copy(
                notifications = listOf(
                    com.lumina.engine.protocol.DesktopCompanionNotification(1, "Signal", "Ana", "Pushed the fix, can you look?"),
                    com.lumina.engine.protocol.DesktopCompanionNotification(2, "Omarchy", "Update available", "omarchy-update to install"),
                ),
            )
        }
        shot("r-more-view", 1440, 900, actions = {
            click(l10n(Res.string.common_more))
            click(l10n(Res.string.ui_view_69bd4e))
        }) { Deck("tokyo-night") }
        shot("r-more-capture", 1440, 900, actions = {
            click(l10n(Res.string.common_more))
            click(l10n(Res.string.ui_capture_share_3da814))
        }) { Deck("tokyo-night") }
        shot("r-more-pointer", 1440, 900, actions = {
            click(l10n(Res.string.common_more))
            click(l10n(Res.string.ui_pointer_bc5de0))
        }) { Deck("tokyo-night") }
        shot("r-notifications", 1440, 900, actions = {
            click(l10n(Res.string.session_notifications_2, "2"))
        }) { Deck("tokyo-night", tweak = notes) }
        shot("r-arrange", 1440, 900, actions = {
            click(l10n(Res.string.session_windows))
            click(l10n(Res.string.fine_arrange))
        }) { Deck("tokyo-night") }
        shot("r-keyboard", 1440, 900, actions = { click(l10n(Res.string.common_keyboard)) }) { Deck("tokyo-night") }
        shot("r-locked", 1440, 900) { Deck("tokyo-night", tweak = { it.copy(locked = true) }) }
        shot("r-palette-empty", 1440, 900, actions = {
            click(l10n(Res.string.session_search_windows_and_actions))
            type("zzzz")
        }) { Deck("tokyo-night") }
        shot("r-phone-menu", 390, 844, actions = { click(l10n(Res.string.session_omarchy_menu)) }) { Deck("tokyo-night") }
        shot("r-phone-more", 390, 844, actions = { click(l10n(Res.string.common_more)) }) { Deck("tokyo-night") }
        shot("r-phone-notifications", 390, 844, actions = {
            click(l10n(Res.string.common_more))
            click(l10n(Res.string.sui_notifications_count, "2"))
        }) { Deck("tokyo-night", tweak = notes) }
        shot("r-light", 1440, 900, "white") { Deck("white") }
        shot("r-light-menu", 1440, 900, "white", actions = { click(l10n(Res.string.session_omarchy_menu)) }) { Deck("white") }
    }

    @Composable
    private fun Launcher(query: String) {
        val entries = listOf(
            com.lumina.ui.components.home.ComputerSearchEntry("lumina:omarchy", "omarchy", "Linux PC · On this network") {},
            com.lumina.ui.components.home.ComputerSearchEntry("lumina:studio", "Mac Studio", "Mac · Online") {},
            com.lumina.ui.components.home.ComputerSearchEntry(
                "action:add",
                "Add computer",
                "Nearby, by address, or set one up",
                com.lumina.ui.components.home.LauncherKind.Action,
                com.lumina.ui.components.home.OmarchyHomeIcons.Add,
            ) {},
            com.lumina.ui.components.home.ComputerSearchEntry(
                "action:share",
                "Share this computer",
                "Let another device connect here",
                com.lumina.ui.components.home.LauncherKind.Action,
                com.lumina.ui.components.home.OmarchyHomeIcons.Upload,
            ) {},
        ) + omarchyWebsiteThemes.map { theme ->
            com.lumina.ui.components.home.ComputerSearchEntry(
                "theme:${theme.id}",
                theme.name,
                if (theme.dark) "Dark theme" else "Light theme",
                com.lumina.ui.components.home.LauncherKind.Theme,
                swatch = theme,
                current = theme.id == "tokyo-night",
            ) {}
        }
        Home(1440)
        com.lumina.ui.components.home.ComputerSearchDialog(entries, {}, {}, initialQuery = query)
    }

    @Test fun lumina_id() {
        shot("invite", 1440, 900) {
            Home(1440)
            com.lumina.ui.components.LuminaInvitationSheet(
                visible = true,
                url = "lumina://host?data=eyJ2ZXJzaW9uIjoxLCJuYW1lIjoib21hcmNoeSJ9",
                webUrl = "https://lumina.app/connect#eyJ2ZXJzaW9uIjoxfQ",
                isLoading = false,
                onCopy = {},
                onDismiss = {},
                deviceId = "482913076",
                password = "k7f-29x",
            )
        }
        shot("invite-qr", 1440, 900, actions = { click(l10n(Res.string.common_qr_code)) }) {
            Home(1440)
            com.lumina.ui.components.LuminaInvitationSheet(
                visible = true,
                url = "lumina://host?data=eyJ2ZXJzaW9uIjoxLCJuYW1lIjoib21hcmNoeSIsImFkZHJlc3MiOiIxMDAuNzQuMTIuNTo0NDMzIn0",
                webUrl = "https://lumina.app/connect#eyJ2ZXJzaW9uIjoxLCJuYW1lIjoib21hcmNoeSJ9",
                isLoading = false,
                onCopy = {},
                onDismiss = {},
                deviceId = "482913076",
                password = "k7f-29x",
            )
        }
        for ((name, typed) in listOf("phone-add-id-empty" to null, "phone-add-id" to "482 913 076")) {
            shot(name, 390, 844, actions = { typed?.let { type(it) } }) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
                com.lumina.ui.components.home.OmarchySetupSheet(
                    preview = null, error = null, busy = false, onPreview = {}, onConfirm = {}, onDismiss = {},
                    onVnc = {}, onRdp = {}, onDiscover = {}, onAddress = {}, onCode = { _, _ -> }, onSupportCode = {},
                    relayEnabled = true, startWithAddress = true,
                )
            }
        }
    }

    @Test fun launcher() {
        shot("launcher", 1440, 900) { Launcher("") }
        shot("launcher-themes", 1440, 900) { Launcher("theme") }
    }

    @Test fun receivedFiles() {
        val files = listOf(
            com.lumina.ui.platform.ReceivedFileHistoryEntry("a", "omarchy", "omarchy", "screenshot-2026-10-08.png", 812_000),
            com.lumina.ui.platform.ReceivedFileHistoryEntry(
                "b",
                "omarchy",
                "omarchy",
                "dotfiles",
                48_000,
                com.lumina.engine.protocol.TransferItemKind.Folder,
            ),
            com.lumina.ui.platform.ReceivedFileHistoryEntry("c", "studio", "Mac Studio", "invoice.pdf", 220_000, receiptUnavailable = true),
        )
        shot("received-error", 1100, 700, "gruvbox") {
            Home(1100)
            com.lumina.ui.components.session.ReceivedFilesHistoryDialog(
                emptyList(), emptySet(), {}, {}, {}, onShowReceivedFiles = {},
                recovery = com.lumina.engine.files.ReceivedCatalogRecovery(
                    loading = false,
                    error = "Couldn’t load the list of received files. The files themselves are safe in the received folder.",
                ),
                onRecover = {}, onClose = {},
            )
        }
        shot("received-files", 1100, 700, "gruvbox") {
            Home(1100)
            com.lumina.ui.components.session.ReceivedFilesHistoryDialog(files, emptySet(), {
            }, {}, {}, onShowReceivedFiles = {}, onClose = {})
        }
    }

    @Test fun themes() {
        shot("theme-picker-elsewhere", 1100, 600) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(32.dp)) {
                OmarchyThemePicker("omarchy", { _, _ -> }, selectedMode = "system", localTheme = null)
            }
        }
        shot("theme-picker-phone", 412, 1000) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp)) {
                OmarchyThemePicker("omarchy:tokyo-night", { _, _ -> }, selectedMode = "dark", localTheme = null)
            }
        }
        shot("theme-picker", 1100, 1400) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(32.dp)) {
                OmarchyThemePicker("omarchy", { _, _ -> }, selectedMode = "system", localTheme = omarchyWebsiteTheme("omarchy:tokyo-night"))
            }
        }
    }

    @Test fun sharing() {
        shot("share-panel", 1100, 800, "tokyo-night") {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                com.lumina.ui.platform.DesktopSharingPanel(
                    running = true,
                    nearbyEnabled = true,
                    tailscaleAddress = "100.74.12.5",
                    connectionCode = "482 913 076",
                    busy = false,
                    error = null,
                    fingerprint = "9f2c41aa07be3d11c4e8905f6ad27b3c11e0f4a98d2c7b6e5f1a0c3d9e8b7a6f",
                    onPairDevice = {},
                    onDismiss = {},
                    onNearbyChange = {},
                    onCopyAddress = {},
                    onCopyCode = {},
                    onStartStop = {},
                )
            }
        }
    }
}
