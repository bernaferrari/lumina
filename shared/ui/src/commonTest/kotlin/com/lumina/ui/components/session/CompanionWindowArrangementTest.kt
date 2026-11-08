package com.lumina.ui.components.session

import androidx.compose.ui.geometry.Offset
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.res.Res
import com.lumina.ui.res.sui_arrange_no_tile_reorder_dispatcher
import com.lumina.ui.text.isText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CompanionWindowArrangementTest {
    private fun snapshot(capabilities: List<String> = emptyList(), withGeometry: Boolean = true) = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        workspaces = listOf(DesktopCompanionWorkspace(1, "code", true, 2)),
        windows = listOf(
            DesktopCompanionWindow(
                "0x10",
                "Editor",
                "Code",
                1,
                focused = true,
                x = 0,
                y = 0,
                width = if (withGeometry) 800 else null,
                height = if (withGeometry) 600 else null,
            ),
            DesktopCompanionWindow(
                "0x20",
                "Terminal",
                "Foot",
                1,
                focused = false,
                x = 800,
                y = 0,
                width = if (withGeometry) 800 else null,
                height = if (withGeometry) 600 else null,
            ),
        ),
        capabilities = capabilities,
        videoEnabled = false,
    )

    @Test
    fun reorderRequiresAdvertisedWindowSpecificDispatch() {
        val unavailable = companionWindowReorderGesture(snapshot(), true, "0x10", "0x20", CompanionWindowReorderPlacement.BEFORE)
        val result = assertIs<CompanionWindowGestureResult.Unavailable>(unavailable)
        assertEquals(CompanionWindowOperation.REORDER_TILES, result.operation)
        assertEquals(CompanionWindowUnavailableReason.HOST_CAPABILITY_NOT_ADVERTISED, result.reason)
        assertTrue(result.message.isText(Res.string.sui_arrange_no_tile_reorder_dispatcher))

        val committed = companionWindowReorderGesture(
            snapshot(capabilities = listOf(COMPANION_REORDER_WINDOW_CAPABILITY)),
            true,
            "0x10",
            "0x20",
            CompanionWindowReorderPlacement.BEFORE,
        )
        assertEquals(
            com.lumina.engine.protocol.DesktopCompanionAction("reorder_window", "0x10@0x20@before"),
            assertIs<CompanionWindowGestureResult.Commit>(committed).action,
        )
    }

    @Test
    fun reorderReleaseOutsideCancelsAndNeverConfusesWorkspaceIdentityWithTileTarget() {
        val result = companionWindowReorderGesture(
            snapshot(capabilities = listOf(COMPANION_REORDER_WINDOW_CAPABILITY)),
            true,
            "0x10",
            null,
            CompanionWindowReorderPlacement.AFTER,
        )
        assertEquals(
            CompanionWindowGestureCancelReason.RELEASE_OUTSIDE_TARGET,
            assertIs<CompanionWindowGestureResult.Cancel>(result).reason,
        )

        val crossWorkspace = snapshot(capabilities = listOf(COMPANION_REORDER_WINDOW_CAPABILITY)).copy(
            workspaces = listOf(DesktopCompanionWorkspace(1, "code", true, 1), DesktopCompanionWorkspace(2, "web", false, 1)),
            windows = snapshot().windows.map { window -> if (window.address == "0x20") window.copy(workspaceId = 2) else window },
        )
        val invalid = companionWindowReorderGesture(crossWorkspace, true, "0x10", "0x20", CompanionWindowReorderPlacement.AFTER)
        assertEquals(
            CompanionWindowUnavailableReason.INVALID_WINDOW_TARGET,
            assertIs<CompanionWindowGestureResult.Unavailable>(invalid).reason,
        )
    }

    @Test
    fun resizeUsesGeometryAndWindowAddressAndProvidesButtonEquivalent() {
        val snapshot = snapshot(capabilities = listOf(COMPANION_RESIZE_WINDOW_CAPABILITY))
        val committed = companionWindowResizeGesture(
            snapshot,
            true,
            "0x10",
            CompanionWindowResizeEdge.BOTTOM_RIGHT,
            targetWidth = 880,
            targetHeight = 680,
        )
        assertEquals(
            com.lumina.engine.protocol.DesktopCompanionAction("resize_window", "0x10@bottom_right@880@680"),
            assertIs<CompanionWindowGestureResult.Commit>(committed).action,
        )

        val unchanged = companionWindowResizeGesture(snapshot, true, "0x10", CompanionWindowResizeEdge.BOTTOM_RIGHT, 800, 600)
        assertEquals(
            CompanionWindowGestureCancelReason.RELEASE_WITHOUT_CHANGE,
            assertIs<CompanionWindowGestureResult.Cancel>(unchanged).reason,
        )

        val noGeometry = companionWindowResizeGesture(
            snapshot(capabilities = listOf(COMPANION_RESIZE_WINDOW_CAPABILITY), withGeometry = false),
            true,
            "0x10",
            CompanionWindowResizeEdge.BOTTOM_RIGHT,
            880,
            680,
        )
        assertEquals(
            CompanionWindowUnavailableReason.GEOMETRY_UNAVAILABLE,
            assertIs<CompanionWindowGestureResult.Unavailable>(noGeometry).reason,
        )
    }

    @Test
    fun windowStateActionsAreExplicitlyTargetedAndCapabilityGated() {
        val unavailable = companionWindowStateAction(snapshot(), true, "fullscreen_window", "0x10")
        assertEquals(null, unavailable)
        assertEquals(
            com.lumina.engine.protocol.DesktopCompanionAction("fullscreen_window", "0x10"),
            companionWindowStateAction(snapshot(capabilities = listOf("window_state")), true, "fullscreen_window", "0x10"),
        )
        assertEquals(
            com.lumina.engine.protocol.DesktopCompanionAction("floating_window", "0x10"),
            companionWindowStateAction(snapshot(capabilities = listOf("window_state")), true, "floating_window", "0x10"),
        )
        assertEquals(null, companionWindowStateAction(snapshot(capabilities = listOf("window_state")), true, "fullscreen_window", "0x30"))
        assertEquals(null, companionWindowStateAction(snapshot(capabilities = listOf("window_state")), true, "menu", "0x10"))
        assertEquals(null, companionWindowStateAction(snapshot(capabilities = listOf("window_state")), true, "close_window", "0x10"))
        assertEquals(
            com.lumina.engine.protocol.DesktopCompanionAction("close_window", "0x10"),
            companionWindowStateAction(snapshot(capabilities = listOf("window_state", "close_window")), true, "close_window", "0x10"),
        )
    }

    @Test
    fun measuredTargetsUseTileIdentityAndConvertCornerDragToDesktopPixels() {
        val tiles = companionWindowLayout(snapshot().windows)
        assertEquals(
            CompanionWindowReorderPlacement.BEFORE,
            companionWindowReorderPlacement(tiles, 400f, 200f, Offset(215f, 80f), "0x20", 8f),
        )
        assertEquals(
            CompanionWindowReorderPlacement.AFTER,
            companionWindowReorderPlacement(tiles, 400f, 200f, Offset(370f, 80f), "0x20", 8f),
        )
        assertEquals("0x10", companionWindowResizeHandleAt(tiles, 400f, 200f, Offset(191f, 163f), 8f, 18f))
        assertEquals(960 to 720, companionWindowResizeDimensions(snapshot().windows, "0x10", Offset(38.4f, 28.8f), 400f, 200f, 8f))
    }

    @Test
    fun center_drop_fullscreen_is_capability_and_target_safe() {
        val withoutCapability = companionWindowFullscreenGesture(snapshot(), true, "0x10", releasedInCenter = true)
        assertEquals(
            CompanionWindowUnavailableReason.HOST_CAPABILITY_NOT_ADVERTISED,
            assertIs<CompanionWindowGestureResult.Unavailable>(withoutCapability).reason,
        )

        val supported = snapshot(capabilities = listOf("window_state"))
        assertEquals(
            CompanionWindowGestureCancelReason.RELEASE_OUTSIDE_TARGET,
            assertIs<CompanionWindowGestureResult.Cancel>(
                companionWindowFullscreenGesture(supported, true, "0x10", releasedInCenter = false),
            ).reason,
        )
        assertEquals(
            com.lumina.engine.protocol.DesktopCompanionAction("fullscreen_window", "0x10"),
            assertIs<CompanionWindowGestureResult.Commit>(
                companionWindowFullscreenGesture(supported, true, "0x10", releasedInCenter = true),
            ).action,
        )
        assertTrue(companionWindowCenterDropContains(400f, 200f, Offset(200f, 100f)))
        assertTrue(!companionWindowCenterDropContains(400f, 200f, Offset(8f, 8f)))
    }
}
