package com.lumina.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class OmarchyDropdownMenuLayoutTest {
    @Test
    fun menuStartsAndEndsAtItsRowsWithoutShrinkingHitTargets() {
        var disconnects = 0
        var dismissals = 0
        val scene = ImageComposeScene(600, 400, Density(1f)) {
            LuminaTheme {
                Box(Modifier.size(48.dp)) {
                    OmarchyDropdownMenu(true, { dismissals++ }, modifier = Modifier.testTag("menu")) {
                        OmarchyDropdownMenuItem(text = { Text("Settings") }, onClick = {})
                        OmarchyDropdownMenuItem(text = { Text("Disconnect") }, onClick = { disconnects++ })
                    }
                }
            }
        }
        try {
            var frameTime = System.nanoTime()
            repeat(40) {
                Snapshot.sendApplyNotifications()
                frameTime += 16_666_667L
                scene.render(frameTime).close()
            }
            val nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            val menu = nodes.single { it.config.getOrNull(SemanticsProperties.TestTag) == "menu" }.boundsInRoot
            fun row(text: String) = nodes.single {
                it.config.getOrNull(SemanticsActions.OnClick) != null &&
                    it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { label -> label.text == text }
            }.also { node ->
                assertEquals(Role.Button, node.config.getOrNull(SemanticsProperties.Role), "$text must expose its action role")
            }.boundsInRoot
            val first = row("Settings")
            val last = row("Disconnect")
            assertEquals(menu.top, first.top, 0.5f, "The menu should not add an outer top gutter")
            assertEquals(menu.bottom, last.bottom, 0.5f, "The menu should not add a blank band after Disconnect")
            assertTrue(first.height >= 48f && last.height >= 48f)
            scene.sendPointerEvent(PointerEventType.Press, last.center, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, last.center, type = PointerType.Mouse)
            assertEquals(1, disconnects)
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
            assertEquals(1, dismissals, "Escape must retain native menu dismissal after removing its outer padding")
        } finally {
            scene.close()
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
}
