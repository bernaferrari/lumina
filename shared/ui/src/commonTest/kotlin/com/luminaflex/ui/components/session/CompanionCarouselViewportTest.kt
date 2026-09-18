package com.luminaflex.ui.components.session

import com.luminaflex.engine.protocol.DesktopCompanionViewport
import com.luminaflex.engine.protocol.DesktopCompanionWindow
import kotlin.test.*

class CompanionCarouselViewportTest {
    private fun window(id: String, x: Int, width: Int = 400, focused: Boolean = false) =
        DesktopCompanionWindow(id, id, id, 1, focused, x = x, y = 0, width = width, height = 600)

    @Test fun twoVisibleWindowsShareOneFrameIndependentOfFocus() {
        val windows = listOf(window("a", 0, focused = true), window("b", 400), window("c", 800))
        val viewport = DesktopCompanionViewport(0, 0, 800, 600)
        val band = carouselViewportBand(windows, viewport)!!
        assertEquals(setOf("a", "b"), band.addresses)
        assertEquals(0f, band.left)
        assertEquals(122f, band.right)
        assertEquals(CarouselAnchor(1, -.5f), carouselAnchor(windows, band))
        val refocused = windows.map { it.copy(focused = it.address == "b") }
        assertEquals(carouselAnchor(windows, band), carouselAnchor(refocused, carouselViewportBand(refocused, viewport)))
    }
    @Test fun threeVisibleWindowsAndClippedEdgesAreRepresented() {
        val windows = listOf(window("a", -100, 200), window("b", 100, 100), window("c", 200, 200), window("d", 400))
        val band = carouselViewportBand(windows, DesktopCompanionViewport(0, 0, 300, 600))!!
        assertEquals(setOf("a", "b", "c"), band.addresses)
        assertEquals(28f, band.left)
        assertEquals(160f, band.right)
        assertEquals(CarouselAnchor(1), carouselAnchor(windows, band))
    }
    @Test fun unknownGeometryFallsBackToFocusedTileWithoutInventingVisibility() {
        val windows = listOf(window("a", 0), window("b", 400, focused = true))
        assertNull(carouselViewportBand(windows, null))
        assertEquals(CarouselAnchor(1), carouselAnchor(windows, null))
        assertNull(carouselViewportBand(windows, DesktopCompanionViewport(0, 900, 800, 600)))
    }
}
