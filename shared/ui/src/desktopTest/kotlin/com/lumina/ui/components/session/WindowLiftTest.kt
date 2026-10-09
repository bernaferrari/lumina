package com.lumina.ui.components.session

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionViewport
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WindowLiftTest {
    private fun snapshot(
        capabilities: List<String> = listOf("reorder_window", "resize_window", "move_window_to_workspace", "close_window"),
    ) = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        workspaces = listOf(
            DesktopCompanionWorkspace(1, "1", active = true, windows = 2),
            DesktopCompanionWorkspace(2, "2", active = false, windows = 0),
        ),
        windows = listOf(
            DesktopCompanionWindow("0x01", "nvim", "nvim", 1, true, x = 0, y = 0, width = 960, height = 1080),
            DesktopCompanionWindow("0x02", "btop", "Alacritty", 1, false, x = 960, y = 0, width = 960, height = 1080),
        ),
        capabilities = capabilities,
        videoEnabled = true,
        workspaceViewport = DesktopCompanionViewport(0, 0, 1920, 1080),
    )

    // The picture fills a 1920×1080 display exactly, so screen and host pixels agree.
    private val frame = LiveWindowFrame(Size(1920f, 1080f), Size(1920f, 1080f), SunshineViewportTransform())
    private val zones = LiftZones.of(Size(1920f, 1080f), edge = 40f, closeWidth = 200f, closeHeight = 60f, closeMargin = 30f)

    private fun resolve(point: Offset, scale: Float = 1f, snap: DesktopCompanionSnapshot = snapshot()): LiftTarget? {
        val rects = liveWindowRects(snap, frame)
        val source = snap.windows.first { it.address == "0x01" }
        return resolveLiftTarget(snap, true, source, point, scale, rects, zones, frame.hostScale(snap))
    }

    @Test fun windowsMapOntoThePicture() {
        val rects = liveWindowRects(snapshot(), frame).associate { it.first.address to it.second }
        assertEquals(960f, rects.getValue("0x02").left)
        assertEquals(1920f, rects.getValue("0x02").right)
    }

    @Test fun droppingOnAnotherWindowSwaps() {
        val target = resolve(Offset(1400f, 300f))
        assertEquals(LiftTarget.Swap("0x02", CompanionWindowReorderPlacement.BEFORE), target)
        assertEquals("reorder_window", liftAction(snapshot(), true, "0x01", target!!)?.type)
    }

    @Test fun theRightEdgeMovesToTheNextWorkspace() {
        assertEquals(LiftTarget.Workspace(2, 1), resolve(Offset(1910f, 540f)))
    }

    @Test fun theCloseZoneClosesOnlyWhenTheHostCan() {
        assertEquals(LiftTarget.Close, resolve(Offset(960f, 1020f)))
        assertNull(resolve(Offset(960f, 1020f), snap = snapshot(listOf("reorder_window"))))
    }

    @Test fun aPinchResizesFromTheWindowsOwnSize() {
        assertEquals(LiftTarget.Resize(1200, 1080), resolve(Offset(500f, 500f), scale = 1.25f))
        // A twitch is not a pinch: the drop still means what's under the finger.
        assertNull(resolve(Offset(500f, 500f), scale = 1.03f))
    }

    @Test fun nothingWithoutHostSupport() {
        assertNull(resolve(Offset(1400f, 300f), snap = snapshot(emptyList())))
    }
}
