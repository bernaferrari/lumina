package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompanionWindowOverviewTest {
    private fun window(address: String, workspace: Int = 1, focused: Boolean = false) =
        DesktopCompanionWindow(address, "Editor", "app", workspace, focused)

    private fun snapshot() = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        workspaces = listOf(DesktopCompanionWorkspace(1, "code", true, 2), DesktopCompanionWorkspace(2, "web", false, 1)),
        windows = listOf(window("0x20", focused = true), window("0x10"), window("0x30", workspace = 2)),
        capabilities = listOf("move_window_to_workspace"),
        videoEnabled = false,
    )

    @Test fun mapHitTestingMatchesLetterboxingAndDrawOrder() {
        val tiles = listOf(
            CompanionWindowTile("left", 0f, 0f, 0.5f, 0.5f),
            CompanionWindowTile("right", 0.5f, 0f, 0.5f, 0.5f),
        )
        assertEquals("left", companionWindowAt(tiles, 400f, 400f, androidx.compose.ui.geometry.Offset(100f, 200f), 8f))
        assertEquals("right", companionWindowAt(tiles, 400f, 400f, androidx.compose.ui.geometry.Offset(300f, 200f), 8f))
        assertNull(companionWindowAt(tiles, 400f, 400f, androidx.compose.ui.geometry.Offset(100f, 20f), 8f))
        assertNull(companionWindowAt(tiles, 10f, 10f, androidx.compose.ui.geometry.Offset.Zero, 8f))
        val zeroExtent = listOf(CompanionWindowTile("zero", 0f, 0f, 0f, 0f))
        assertNull(companionWindowAt(zeroExtent, 400f, 400f, androidx.compose.ui.geometry.Offset(100f, 100f), 8f))
    }

    @Test fun swipeOrderStaysStableWhenHostReordersWindows() {
        val snapshot = snapshot()
        assertEquals("0x10", companionWindowNeighbor(snapshot, 1)?.address)
        assertEquals("0x10", companionWindowNeighbor(snapshot.copy(windows = snapshot.windows.reversed()), -1)?.address)
        assertNull(companionWindowNeighbor(snapshot.copy(windows = listOf(window("0x20", focused = true))), 1))
    }

    @Test fun movesRequireCurrentCapabilitiesPermissionsAndTargets() {
        val snapshot = snapshot()
        assertEquals("0x20@2", companionMoveAction(snapshot, true, "0x20", 2)?.target)
        assertNull(companionMoveAction(snapshot, false, "0x20", 2))
        assertNull(companionMoveAction(snapshot.copy(capabilities = emptyList()), true, "0x20", 2))
        assertNull(companionMoveAction(snapshot, true, "0x99", 2))
        assertNull(companionMoveAction(snapshot, true, "0x20", 3))
        assertNull(companionMoveAction(snapshot, true, "0x20", 1))
        assertNull(companionMoveAction(snapshot.copy(supported = false), true, "0x20", 2))
    }

    @Test fun dropTargetCommitsOnlyInsideCurrentWorkspaceZone() {
        val row = androidx.compose.ui.geometry.Rect(0f, 0f, 240f, 64f)
        val bounds = mapOf(
            2 to androidx.compose.ui.geometry.Rect(8f, 8f, 104f, 56f),
            4 to androidx.compose.ui.geometry.Rect(120f, 8f, 232f, 56f),
        )
        assertEquals(2, companionWindowDropTarget(androidx.compose.ui.geometry.Offset(40f, 32f), row, listOf(2, 4), bounds))
        assertEquals(4, companionWindowDropTarget(androidx.compose.ui.geometry.Offset(180f, 32f), row, listOf(2, 4), bounds))
        assertNull(companionWindowDropTarget(androidx.compose.ui.geometry.Offset(40f, 80f), row, listOf(2, 4), bounds))
        assertNull(companionWindowDropTarget(androidx.compose.ui.geometry.Offset(108f, 32f), row, listOf(2, 4), bounds))
    }

    @Test fun oldHostSnapshotsRemainUsableWithoutGeometryOrMoves() {
        val old = Json.decodeFromString<DesktopCompanionSnapshot>(
            """{"schema":1,"supported":true,"video_enabled":false,"windows":[{"address":"0x10","title":"A","app":"B","workspace_id":1,"focused":true}]}""",
        )
        assertTrue(old.capabilities.isEmpty())
        assertTrue(companionWindowLayout(old.windows).isEmpty())
        assertNull(companionMoveAction(old, true, "0x10", 2))
    }

    @Test fun layoutKeepsAspectAndHandlesNegativeMonitorCoordinates() {
        val left = window("0x10").copy(x = -1000, y = -200, width = 1000, height = 500)
        val right = window("0x20").copy(x = 0, y = -200, width = 1000, height = 500)
        val tiles = companionWindowLayout(listOf(left, right, window("0x30")))
        assertEquals(2, tiles.size)
        assertEquals(0f, tiles[0].left)
        assertEquals(0.5f, tiles[1].left)
        assertEquals(0.5f, tiles[0].width)
        assertEquals(0.25f, tiles[0].height)
    }

    @Test fun extremeCoordinatesDoNotOverflowAndInvalidSizesAreIgnored() {
        val tiles = companionWindowLayout(
            listOf(
                window("0x10").copy(x = Int.MIN_VALUE, y = 0, width = Int.MAX_VALUE, height = 100),
                window("0x20").copy(x = Int.MAX_VALUE, y = 0, width = Int.MAX_VALUE, height = 100),
                window("0x30").copy(x = 0, y = 0, width = 0, height = 10),
            ),
        )
        assertEquals(2, tiles.size)
        assertTrue(tiles.all { it.left.isFinite() && it.width > 0 && it.left + it.width <= 1.0001f })
    }
}
