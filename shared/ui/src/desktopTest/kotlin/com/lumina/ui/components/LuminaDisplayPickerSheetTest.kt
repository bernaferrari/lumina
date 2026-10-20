package com.lumina.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.RemoteDisplay
import com.lumina.ui.res.Res
import com.lumina.ui.res.cancel
import com.lumina.ui.res.ui_displays_98d152
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Actual picker interactions; the owning controller confirms selection and closes the picker. */
@OptIn(ExperimentalComposeUiApi::class)
class LuminaDisplayPickerSheetTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    private inner class Picker : AutoCloseable {
        var visible by mutableStateOf(true)
        var selectedIndex by mutableStateOf(2)
        val selections = mutableListOf<Int>()
        var dismissals = 0
        val scene = ImageComposeScene(900, 700, Density(1f)) {
            LuminaTheme {
                LuminaDisplayPickerSheet(
                    visible = visible,
                    displays = listOf(
                        RemoteDisplay(2, 1920, 1080, "DP-1", primary = true),
                        RemoteDisplay(7, 2560, 1440, "HDMI-A-1"),
                    ),
                    selectedIndex = selectedIndex,
                    onDismiss = {
                        dismissals++
                        visible = false
                    },
                    onSelect = { selections.add(it) },
                )
            }
        }

        init {
            draw()
        }

        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
        }

        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }

        fun display(name: String) = nodes().first { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == name } == true
                }
        }

        fun click(node: SemanticsNode) {
            val point = node.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
        }

        fun closeButton() = nodes().first { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                descendants(node).any {
                    l10n(Res.string.cancel) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }
        }

        override fun close() = scene.close()
    }

    @Test
    fun choosingSparseDisplayDispatchesOnceWithoutDismissalOrOptimisticSelection() = Picker().use { picker ->
        picker.click(picker.display("HDMI-A-1"))
        assertEquals(listOf(7), picker.selections, "The actual display ID must be dispatched exactly once")
        assertEquals(0, picker.dismissals, "Only the owning controller may close after an accepted selection")
        assertTrue(picker.visible, "A pending or rejected display switch must leave the picker usable")
        assertTrue(picker.display("DP-1").config[SemanticsProperties.Selected])
        assertFalse(picker.display("HDMI-A-1").config[SemanticsProperties.Selected])

        picker.selectedIndex = 7
        picker.draw()
        assertFalse(picker.display("DP-1").config[SemanticsProperties.Selected])
        assertTrue(picker.display("HDMI-A-1").config[SemanticsProperties.Selected])
        assertEquals(listOf(7), picker.selections, "Updating the confirmed selection must not dispatch another switch")
        assertEquals(0, picker.dismissals)
    }

    @Test
    fun explicitCloseDismissesOnceWithoutSelectingADisplay() = Picker().use { picker ->
        picker.click(picker.closeButton())
        assertEquals(1, picker.dismissals)
        assertTrue(picker.selections.isEmpty())
        assertFalse(picker.visible)
        assertFalse(
            picker.nodes().any {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == l10n(Res.string.ui_displays_98d152) } == true
            },
        )
    }
}
