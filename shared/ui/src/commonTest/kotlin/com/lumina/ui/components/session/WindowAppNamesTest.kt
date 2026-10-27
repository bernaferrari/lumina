package com.lumina.ui.components.session

import kotlin.test.Test
import kotlin.test.assertEquals

class WindowAppNamesTest {
    @Test fun knownAppsUseTheirProductName() {
        assertEquals("Foot", windowAppName("foot"))
        assertEquals("Neovim", windowAppName("nvim"))
        assertEquals("Chromium", windowAppName("chromium"))
    }

    @Test fun browserWebAppsShowTheirSite() {
        assertEquals("trailhead.localhost", windowAppName("chrome-trailhead.localhost__-Default"))
        assertEquals("app.example.com", windowAppName("chrome-www.app.example.com__-Default"))
    }

    @Test fun reverseDomainIdsShowTheirLastPart() {
        assertEquals("Files", windowAppName("org.gnome.Nautilus"))
        assertEquals("Ghostty", windowAppName("com.mitchellh.ghostty"))
    }

    @Test fun unknownIdsKeepTheirSpellingCapitalisedWhenLowerCase() {
        assertEquals("Lazygit", windowAppName("lazygit"))
        assertEquals("Mission center", windowAppName("mission-center"))
        assertEquals("GIMP", windowAppName("GIMP"))
        assertEquals("", windowAppName(" "))
    }
}
