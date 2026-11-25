package com.lumina.engine.protocol

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopModesWireTest {
    @Test fun oldWorkspacesKeepLegacyDefaults() {
        val workspace = Json.decodeFromString<DesktopCompanionWorkspace>("""{"id":1,"name":"1","active":true,"windows":0}""")
        assertNull(workspace.monitor)
        assertNull(workspace.layout)
        assertFalse(workspace.visible)
    }

    @Test fun monitorLayoutAndMinimizedOriginSurviveWireRoundTrip() {
        val workspace = DesktopCompanionWorkspace(12, "Work", true, 2, "DP-1", "floating", true)
        assertEquals(
            workspace,
            Json.decodeFromString<DesktopCompanionWorkspace>(Json.encodeToString(DesktopCompanionWorkspace.serializer(), workspace)),
        )
        val window = DesktopCompanionWindow("0x42", "Editor", "editor", -99, false, minimized = true, restoreWorkspace = 12)
        val decoded = Json.decodeFromString<DesktopCompanionWindow>(Json.encodeToString(DesktopCompanionWindow.serializer(), window))
        assertTrue(decoded.minimized)
        assertEquals(12, decoded.restoreWorkspace)
        for (action in listOf("workspace_layout", "minimize_window", "restore_window", "move_floating_window")) {
            assertEquals(DesktopCompanionPermission.INPUT, DesktopCompanionActionKind.fromWire(action).permission)
        }
    }
}
