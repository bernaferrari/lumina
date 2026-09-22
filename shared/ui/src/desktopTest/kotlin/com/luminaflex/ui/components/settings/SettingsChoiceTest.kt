package com.luminaflex.ui.components.settings

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.luminaflex.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class SettingsChoiceTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test
    fun flatChoicesKeepRadioSelectionAndDisabledInput() {
        var selected by mutableStateOf("first")
        var enabled by mutableStateOf(true)
        var changes = 0
        val scene = ImageComposeScene(390, 200, Density(1f, 1.5f)) {
            LuminaTheme {
                ConnectedChoiceRow(
                    listOf("first" to "First", "second" to "Second"),
                    selected,
                    enabled,
                    onSelected = {
                        selected = it
                        changes++
                    },
                )
            }
        }
        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
        }
        fun choice(label: String) = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.single {
            it.config.getOrNull(SemanticsProperties.Role) == Role.RadioButton &&
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }
        fun click(label: String) {
            val point = choice(label).boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
        }
        try {
            draw()
            assertTrue(choice("Second").boundsInRoot.height >= 48)
            click("Second")
            assertEquals("second", selected)
            assertTrue(choice("Second").config[SemanticsProperties.Selected])
            click("Second")
            assertEquals(1, changes, "Selecting an already selected radio choice is a no-op")
            enabled = false
            draw()
            click("First")
            assertEquals("second", selected)
            assertEquals(1, changes)
        } finally {
            scene.close()
        }
    }
}
