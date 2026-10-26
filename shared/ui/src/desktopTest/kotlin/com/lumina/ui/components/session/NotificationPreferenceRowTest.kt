package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.Density
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class NotificationPreferenceRowTest {
    @Test fun bothConsentRowsHaveOneFullWidthSwitchTargetAndIndependentCallbacks() {
        var content by mutableStateOf(false)
        var banners by mutableStateOf(false)
        var contentChanges = 0
        var bannerChanges = 0
        val scene = ImageComposeScene(320, 120, Density(1f)) {
            LuminaTheme {
                Column {
                    NotificationPreferenceRow("Show message text", content) {
                        content = it
                        contentChanges++
                    }
                    NotificationPreferenceRow("Pop up new ones", banners) {
                        banners = it
                        bannerChanges++
                    }
                }
            }
        }
        try {
            scene.settle()
            assertEquals(2, scene.nodes().count { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch })
            for (title in listOf("Show message text", "Pop up new ones")) {
                val row = scene.switch(title)
                assertEquals(320f, row.boundsInRoot.width)
                assertTrue(row.boundsInRoot.height >= 48f)
                assertEquals(ToggleableState.Off, row.config[SemanticsProperties.ToggleableState])
                assertEquals(1, descendants(row).count { it.config.getOrNull(SemanticsActions.OnClick) != null })
            }
            // Empty padding at both ends is part of the same target as the label and switch.
            scene.click(Offset(2f, 24f))
            assertTrue(content)
            assertEquals(1, contentChanges)
            assertFalse(banners)
            scene.click(Offset(318f, 24f))
            assertFalse(content)
            assertEquals(2, contentChanges, "The visual switch must not create a second toggle")
            scene.click(Offset(318f, 72f))
            assertTrue(banners)
            assertEquals(1, bannerChanges)
            assertEquals(ToggleableState.On, scene.switch("Pop up new ones").config[SemanticsProperties.ToggleableState])
        } finally {
            scene.close()
        }
    }

    @Test fun hoveringTheSwitchHighlightsTheEntireRowIncludingItsOuterPadding() {
        val scene = ImageComposeScene(320, 120, Density(1f)) {
            LuminaTheme { NotificationPreferenceRow("Show message text", false, {}) }
        }
        try {
            scene.settle()
            val before = scene.color(2, 24)
            scene.sendPointerEvent(PointerEventType.Move, Offset(290f, 24f), type = PointerType.Mouse)
            scene.settle()
            val left = scene.color(2, 24)
            val right = scene.color(318, 24)
            assertNotEquals(before, left, "Hovering the switch must light the full row")
            assertEquals(left, right, "Both outer edges use the same row-wide highlight")
        } finally {
            scene.close()
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.switch(label: String) = nodes().single {
        it.config.getOrNull(SemanticsProperties.Role) == Role.Switch &&
            label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }
    private fun ImageComposeScene.click(point: Offset) {
        sendPointerEvent(PointerEventType.Press, point, type = PointerType.Mouse)
        sendPointerEvent(PointerEventType.Release, point, type = PointerType.Mouse)
        settle()
    }
    private fun ImageComposeScene.color(x: Int, y: Int) = render().use { it.toComposeImageBitmap().toPixelMap()[x, y] }
    private fun ImageComposeScene.settle() {
        repeat(5) {
            Snapshot.sendApplyNotifications()
            render().close()
        }
    }
}
