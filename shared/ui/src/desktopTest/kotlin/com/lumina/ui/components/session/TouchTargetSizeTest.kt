package com.lumina.ui.components.session

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.DesktopCompanionNotification
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_about_these_readings
import com.lumina.ui.res.session_close_performance_graphs
import com.lumina.ui.res.session_notifications
import com.lumina.ui.res.session_position_performance_graphs
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Icon buttons that were squeezed to 40–44dp: their 48dp touch target overlapped the
 * neighbouring button, so a tap near the edge went to the wrong control.
 */
@OptIn(ExperimentalComposeUiApi::class)
class TouchTargetSizeTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.button(label: String) = nodes().single {
        it.config.getOrNull(SemanticsActions.OnClick) != null &&
            descendants(it).any { child -> child.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
    }
    private fun ImageComposeScene.settle() = repeat(8) {
        Snapshot.sendApplyNotifications()
        render(it * 16_000_000L)
    }

    @Test
    fun performanceHeaderButtonsHaveSeparateFullSizeTargets() {
        val scene = ImageComposeScene(500, 600, Density(1f)) {
            LuminaTheme {
                SessionPerformanceGraphs(
                    listOf(SessionPerformanceSample(30_000, fps = 60.0, presented = true)),
                    true,
                    true,
                    {},
                    Modifier.fillMaxSize(),
                )
            }
        }
        try {
            scene.settle()
            // An icon button draws a 40dp container and extends its touch target to 48dp
            // around the centre; squeezing its slot below 48dp made neighbours share taps.
            val buttons = listOf(
                l10n(Res.string.session_about_these_readings),
                l10n(Res.string.session_position_performance_graphs),
                l10n(Res.string.session_close_performance_graphs),
            )
                .map { label ->
                    val center = scene.button(label).boundsInRoot.center
                    label to Rect(center.x - 24f, center.y - 24f, center.x + 24f, center.y + 24f)
                }
            for ((index, current) in buttons.withIndex()) {
                for (other in buttons.drop(index + 1)) {
                    assertFalse(
                        current.second.overlaps(other.second),
                        "${current.first} and ${other.first} must not share touch area",
                    )
                }
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun notificationIndicatorIsAFullSizeButton() {
        val scene = ImageComposeScene(800, 600, Density(1f)) {
            LuminaTheme {
                CompanionNotifications(
                    notifications = listOf(DesktopCompanionNotification(1, "Signal", "Ana", "Lunch?")),
                    available = true,
                    bannersEnabled = false,
                    onBannersEnabledChange = {},
                )
            }
        }
        try {
            scene.settle()
            val indicator = scene.button(l10n(Res.string.session_notifications))
            assertEquals(Role.Button, indicator.config.getOrNull(SemanticsProperties.Role))
            assertTrue(indicator.boundsInRoot.height >= 48f, "Indicator target was ${indicator.boundsInRoot}")
        } finally {
            scene.close()
        }
    }
}
