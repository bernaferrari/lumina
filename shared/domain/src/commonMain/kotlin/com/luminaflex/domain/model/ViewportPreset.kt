package com.luminaflex.domain.model

import kotlinx.serialization.Serializable

/**
 * Logical viewport size for phone/tablet simulation.
 * [widthDp] and [heightDp] of 0 mean unconstrained (fill window).
 */
@Serializable
data class ViewportPreset(val id: String, val label: String, val widthDp: Int, val heightDp: Int) {
    val isFull: Boolean get() = widthDp <= 0 || heightDp <= 0

    val aspectRatio: Float?
        get() = if (isFull) null else widthDp.toFloat() / heightDp.coerceAtLeast(1)

    companion object {
        val Full = ViewportPreset("full", "Full window", 0, 0)

        val IPhone15Pro = ViewportPreset("iphone_15_pro", "iPhone 15 Pro", 393, 852)
        val Pixel8 = ViewportPreset("pixel_8", "Pixel 8", 412, 915)
        val GalaxyS24 = ViewportPreset("galaxy_s24", "Galaxy S24", 360, 780)
        val IPhoneSe = ViewportPreset("iphone_se", "iPhone SE", 375, 667)
        val Tablet10 = ViewportPreset("tablet_10", "Tablet 10\"", 800, 1280)

        fun matchStream(widthPx: Int, heightPx: Int): ViewportPreset {
            if (widthPx <= 0 || heightPx <= 0) return Full
            val maxEdge = 920
            val scale = minOf(maxEdge.toFloat() / maxOf(widthPx, heightPx), 1f)
            return ViewportPreset(
                id = "match_stream",
                label = "Match stream",
                widthDp = (widthPx * scale).toInt().coerceAtLeast(280),
                heightDp = (heightPx * scale).toInt().coerceAtLeast(480),
            )
        }

        val defaults: List<ViewportPreset> =
            listOf(
                Full,
                IPhone15Pro,
                Pixel8,
                GalaxyS24,
                IPhoneSe,
                Tablet10,
            )

        fun byId(id: String): ViewportPreset = defaults.find { it.id == id } ?: Full

        fun cycle(current: ViewportPreset, streamFrame: Pair<Int, Int>?): ViewportPreset {
            val ordered =
                buildList {
                    addAll(defaults)
                    streamFrame?.let { (w, h) ->
                        if (h > w) add(matchStream(w, h))
                    }
                }.distinctBy { it.id }

            val index = ordered.indexOfFirst { it.id == current.id }.coerceAtLeast(0)
            return ordered[(index + 1) % ordered.size]
        }
    }
}
