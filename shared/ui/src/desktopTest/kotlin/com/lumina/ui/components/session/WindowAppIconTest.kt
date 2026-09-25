package com.lumina.ui.components.session

import com.lumina.ui.components.home.OmarchyHomeIcons
import kotlin.test.Test
import kotlin.test.assertEquals

class WindowAppIconTest {
    @Test fun hyprlandClassesMapToMatchingIcons() {
        assertEquals(OmarchyHomeIcons.Terminal, windowAppIcon("com.mitchellh.ghostty"))
        assertEquals(OmarchyHomeIcons.Terminal, windowAppIcon("Alacritty"))
        assertEquals(OmarchyHomeIcons.Globe, windowAppIcon("chromium"))
        assertEquals(OmarchyHomeIcons.Code, windowAppIcon("code-oss"))
        assertEquals(OmarchyHomeIcons.Folder, windowAppIcon("org.gnome.Nautilus"))
        assertEquals(OmarchyHomeIcons.Chat, windowAppIcon("Signal"))
        assertEquals(OmarchyHomeIcons.Square, windowAppIcon("mpv"))
    }
}
