package com.lumina.ui.components.session

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionViewport
import com.lumina.engine.protocol.DesktopCompanionWindow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReadableOpeningZoomTest {
    @Test
    fun aPictureThatFillsMostOfTheAreaStaysFitted() {
        assertEquals(1f, readableOpeningZoom(1f))
        assertEquals(1f, readableOpeningZoom(1.4f))
    }

    @Test
    fun aThinBandOnAnUprightPhoneOpensFillingTheHeight() {
        // 16:9 on a 390 x 700 area: the fitted picture is 219 tall.
        assertEquals(700f / 219f, readableOpeningZoom(700f / 219f))
        assertEquals(1.7f, readableOpeningZoom(1.7f))
    }

    @Test
    fun theOpeningZoomStopsAtFourTimes() {
        assertEquals(4f, readableOpeningZoom(9f))
    }

    @Test
    fun degenerateSizesStayFitted() {
        assertEquals(1f, readableOpeningZoom(Float.NaN))
        assertEquals(1f, readableOpeningZoom(Float.POSITIVE_INFINITY))
    }

    private val area = Size(400f, 800f)
    private val video = Size(1920f, 1080f)
    private val zoom = 800f / 225f // fills the height

    @Test
    fun withoutAFocusTheOpeningStaysCentred() {
        assertEquals(Offset.Zero, openingPan(area, video, zoom, null))
    }

    @Test
    fun aWideFocusedWindowOpensAtItsStart() {
        // The left half of the desktop: its left edge lands at the left of the area.
        val pan = openingPan(area, video, zoom, Rect(0f, 0f, .5f, 1f))
        assertEquals(400f * zoom / 2f - 200f, pan.x, .5f)
        assertEquals(0f, pan.y, .5f)
    }

    @Test
    fun aNarrowFocusedWindowOpensCentredOnIt() {
        // A window a quarter of the visible width, at the right: centred on it, within the picture.
        val pan = openingPan(area, video, 2f, Rect(.70f, .2f, .74f, .3f))
        val imageWidth = 400f * 2f
        assertEquals(-(.72f - .5f) * imageWidth, pan.x, .5f)
    }

    @Test
    fun keyboardWindowFitCentersTheRightHandEditorAndKeepsItsFullHeightVisible() {
        val area = Size(400f, 300f)
        val video = Size(1920f, 1080f)
        val focus = Rect(.5f, 0f, 1f, 1f)
        val fitted = fitWindowTransform(area, video, focus)
        assertEquals(300f / 225f, fitted.zoom)
        assertEquals(-((400f * fitted.zoom - area.width) / 2f), fitted.pan.x)
        assertEquals(0f, fitted.pan.y)
    }

    @Test
    fun theFocusedWindowComesFromTheHostGeometry() {
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = true,
            workspaceViewport = DesktopCompanionViewport(0, 0, 1920, 1080),
            windows = listOf(
                DesktopCompanionWindow("a", "Editor", "nvim", 1, focused = false, x = 0, y = 0, width = 960, height = 1080),
                DesktopCompanionWindow("b", "Tests", "foot", 1, focused = true, x = 960, y = 0, width = 960, height = 1080),
            ),
        )
        assertEquals(Rect(.5f, 0f, 1f, 1f), focusedWindowFraction(snapshot))
        assertNull(focusedWindowFraction(snapshot.copy(workspaceViewport = null)))
    }
}
