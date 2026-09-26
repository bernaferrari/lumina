package com.lumina.ui.components.session

import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionControlDeckModelTest {
    private val theme = DesktopCompanionTheme("Garden", "#111311", "#E6E8DB", "#BBC986")

    @Test fun hostThemeIsDroppedWhenMatchHostIsOff() {
        assertNull(resolveHostTheme(theme, matchHostTheme = false))
    }

    @Test fun hostThemePassesThroughOnlyWhenMatchHostIsOn() {
        assertEquals(theme, resolveHostTheme(theme, matchHostTheme = true))
        assertNull(resolveHostTheme(null, matchHostTheme = true))
        assertNull(resolveHostTheme(null, matchHostTheme = false))
    }

    @Test fun narrowHeadersCollapseTheWorkspaceStrip() {
        assertTrue(compactSessionHeader(412.dp))
        assertTrue(compactSessionHeader(599.dp))
        assertFalse(compactSessionHeader(600.dp))
        assertFalse(compactSessionHeader(900.dp))
    }
}
