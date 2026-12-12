package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.res.Res
import com.lumina.ui.res.default_workspace_layout
import com.lumina.ui.res.desktop_workspace_layout
import com.lumina.ui.res.menu_default_agent_item
import com.lumina.ui.res.menu_install_app
import com.lumina.ui.res.session_back_to_the_computer_s_screen
import com.lumina.ui.res.session_empty
import com.lumina.ui.res.session_workspace
import com.lumina.ui.res.sui_display_size
import com.lumina.ui.res.sui_palette_screen_off_detail
import com.lumina.ui.res.sui_palette_screen_on_detail
import com.lumina.ui.res.sui_palette_screen_on_title
import com.lumina.ui.res.sui_palette_window_count
import com.lumina.ui.res.sui_value_pair
import com.lumina.ui.res.sui_workspace_named
import com.lumina.ui.testing.l10n

/** [rememberPaletteCopy] outside composition, resolved the same way, for palette tests. */
internal fun resolvedPaletteCopy(snapshot: DesktopCompanionSnapshot): PaletteCopy = PaletteCopy(
    screenOffTitle = l10n(Res.string.session_back_to_the_computer_s_screen),
    screenOffDetail = l10n(Res.string.sui_palette_screen_off_detail),
    screenOnTitle = l10n(Res.string.sui_palette_screen_on_title),
    screenOnDetail = l10n(Res.string.sui_palette_screen_on_detail),
    displaySize = l10n(Res.string.sui_display_size),
    workspace = l10n(Res.string.session_workspace),
    workspaceNamed = l10n(Res.string.sui_workspace_named),
    workspaceLayout = l10n(Res.string.desktop_workspace_layout),
    defaultLayout = l10n(Res.string.default_workspace_layout),
    modeLabels = WorkspaceMode.entries.associateWith { l10n(it.label) },
    valuePair = l10n(Res.string.sui_value_pair),
    emptyWorkspace = l10n(Res.string.session_empty),
    windowCounts = snapshot.workspaces.map { it.windows }.filter { it > 0 }.distinct()
        .associateWith { l10n(Res.plurals.sui_palette_window_count, it, it) },
    keyNames = hyprlandKeyNames.mapValues { l10n(it.value) },
    installItem = l10n(Res.string.menu_install_app),
    defaultAgentItem = l10n(Res.string.menu_default_agent_item),
)

/** [companionPaletteEntries] with the copy the screen would resolve. */
internal fun paletteEntries(
    snapshot: DesktopCompanionSnapshot,
    displayTarget: String? = null,
    virtualDisplayLab: Boolean = false,
): List<PaletteEntry> = companionPaletteEntries(snapshot, displayTarget, virtualDisplayLab, resolvedPaletteCopy(snapshot))
