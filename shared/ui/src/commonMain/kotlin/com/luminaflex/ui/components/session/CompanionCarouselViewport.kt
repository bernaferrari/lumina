package com.luminaflex.ui.components.session

import com.luminaflex.engine.protocol.DesktopCompanionViewport
import com.luminaflex.engine.protocol.DesktopCompanionWindow
import kotlin.math.roundToInt

internal const val CarouselTileSize = 56f
internal const val CarouselTileStride = 66f
internal data class CarouselViewportBand(val left: Float, val right: Float, val addresses: Set<String>)
internal data class CarouselAnchor(val page: Int, val offset: Float = 0f)

/** Project monitor intersections onto the icon strip, including partial edge windows. */
internal fun carouselViewportBand(windows: List<DesktopCompanionWindow>, viewport: DesktopCompanionViewport?): CarouselViewportBand? {
    if (viewport == null || viewport.width <= 0 || viewport.height <= 0) return null
    val left = viewport.x.toDouble()
    val top = viewport.y.toDouble()
    val right = left + viewport.width
    val bottom = top + viewport.height
    val spans = windows.mapIndexedNotNull { index, window ->
        val x = window.x?.toDouble() ?: return@mapIndexedNotNull null
        val y = window.y?.toDouble() ?: return@mapIndexedNotNull null
        val width = window.width?.takeIf { it > 0 } ?: return@mapIndexedNotNull null
        val height = window.height?.takeIf { it > 0 } ?: return@mapIndexedNotNull null
        if (y >= bottom || y + height <= top) return@mapIndexedNotNull null
        val start = maxOf(x, left)
        val end = minOf(x + width, right)
        if (end <= start) return@mapIndexedNotNull null
        Triple(index * CarouselTileStride + ((start - x) / width * CarouselTileSize).toFloat(),
            index * CarouselTileStride + ((end - x) / width * CarouselTileSize).toFloat(), window.address)
    }
    return if (spans.isEmpty()) null else CarouselViewportBand(spans.minOf { it.first }, spans.maxOf { it.second }, spans.map { it.third }.toSet())
}

internal fun carouselAnchor(windows: List<DesktopCompanionWindow>, band: CarouselViewportBand?): CarouselAnchor {
    if (band == null) return CarouselAnchor(windows.indexOfFirst { it.focused }.coerceAtLeast(0))
    val center = ((band.left + band.right) / 2f - CarouselTileSize / 2f) / CarouselTileStride
    val page = center.roundToInt().coerceIn(0, (windows.size - 1).coerceAtLeast(0))
    return CarouselAnchor(page, (center - page).coerceIn(-.5f, .5f))
}
