package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_open
import com.lumina.ui.res.session_options_for
import com.lumina.ui.res.ui_open_window_14fc93
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class PickerWindowRowInteractionTest {
    @Test fun appGlyphSharesWholeRowHoverAndFocusWhileMoreRemainsIndependent() {
        val window = DesktopCompanionWindow("chromium", "New Tab", "Chromium", 1, false)
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = true,
            workspaces = listOf(DesktopCompanionWorkspace(1, "1", true, 1)),
            windows = listOf(window),
        )
        val controller = WindowArrangeController()
        var selections = 0
        val scene = ImageComposeScene(400, 100, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    PickerWindowRow(
                        window = window, snapshot = snapshot, enabled = true, highlighted = false, pending = false,
                        onFocus = {}, onFocusChanged = {}, onSelect = { selections++ }, invoke = {},
                        compact = false, groupLast = true, controller = controller, moveTarget = false, swapEdge = null,
                        abilities = WindowArrangeAbilities(false, false, false), onKey = { false }, onCommit = { _, _ -> },
                        onWindowState = {},
                    )
                }
            }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        fun named(name: String) = nodes().single {
            name in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }
        fun settle() {
            repeat(8) {
                Snapshot.sendApplyNotifications()
                scene.render().close()
            }
        }
        fun colors() = scene.render().use { image ->
            val pixels = image.toComposeImageBitmap().toPixelMap()
            // Sample blank icon padding, the icon/text gap, and the end of More's region.
            listOf(pixels[12, 20], pixels[48, 20], pixels[395, 20])
        }
        fun hover(point: Offset) {
            scene.sendPointerEvent(PointerEventType.Move, point, type = PointerType.Mouse)
            settle()
        }
        try {
            settle()
            val resting = colors()
            assertEquals(resting[1], resting[0], "The app icon must not have its own bordered/background tile")
            assertEquals(
                2,
                nodes().count { it.config.getOrNull(SemanticsActions.OnClick) != null },
                "Only the row and More are interactive",
            )
            hover(Offset(25f, 32f))
            val hovered = colors()
            assertEquals(window.address, controller.hovered)
            assertNotEquals(resting[1], hovered[1], "Hovering the icon highlights the entire item")
            assertEquals(hovered[1], hovered[0])
            assertEquals(hovered[1], hovered[2], "The shared item treatment extends behind More")
            hover(Offset(375f, 32f))
            assertEquals(window.address, controller.hovered, "Moving over More keeps the row highlighted")
            hover(Offset(-10f, -10f))
            named(l10n(Res.string.session_open, "New Tab", "Chromium"))
                .config[SemanticsActions.RequestFocus].action!!.invoke()
            settle()
            val focused = colors()
            assertNotEquals(resting[1], focused[1], "Keyboard focus receives the same full-item treatment")
            assertEquals(focused[1], focused[0])
            named(l10n(Res.string.session_options_for, "New Tab")).config[SemanticsActions.OnClick].action!!.invoke()
            settle()
            assertEquals(0, selections, "Opening More cannot also select the window")
            assertTrue(
                nodes().any {
                    it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text ->
                        text.text ==
                            l10n(Res.string.ui_open_window_14fc93)
                    }
                },
            )
        } finally {
            scene.close()
        }
    }
}
