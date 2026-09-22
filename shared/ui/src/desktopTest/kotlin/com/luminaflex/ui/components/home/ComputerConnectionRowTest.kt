package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.luminaflex.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class ComputerConnectionRowTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.unmergedRootSemanticsNode) }
    private fun SemanticsNode.hasText(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true

    @Test
    fun statusAdaptsWithoutShrinkingManagementTargetOrTriggeringConnection() {
        for ((width, scale) in listOf(840 to 1f, 390 to 1f, 320 to 1.8f, 840 to 1.8f)) {
            var connections = 0
            val scene = ImageComposeScene(width, 500, Density(1f, scale)) {
                LuminaTheme {
                    Column {
                        ComputerConnectionRow(
                            title = "Studio workstation",
                            subtitle = "192.0.2.10:4433",
                            status = "Nearby",
                            onConnect = { connections++ },
                            onEdit = {},
                            onRemove = {},
                        )
                    }
                }
            }
            try {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { directory ->
                    File(directory).mkdirs()
                    File(directory, "computer-row-$width-$scale.png").writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
                val status = scene.nodes().single { it.hasText("Nearby") }.boundsInRoot
                val address = scene.nodes().single { it.hasText("192.0.2.10:4433") }.boundsInRoot
                assertTrue(status.left >= 0 && status.right <= width)
                if (width >= 560 && scale <= 1.3f) {
                    assertTrue(
                        status.left > address.left && status.top < address.bottom,
                        "Wide normal text uses trailing status: width=$width scale=$scale status=$status address=$address",
                    )
                } else {
                    assertTrue(status.top >= address.bottom, "Compact or enlarged text stacks status below identity")
                }
                val options = scene.nodes().filter { node ->
                    node.config.getOrNull(SemanticsActions.OnClick) != null &&
                        descendants(node).any {
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { value ->
                                value.contains("Studio workstation")
                            } ==
                                true
                        }
                }.minBy { it.boundsInRoot.width }
                assertTrue(options.boundsInRoot.width >= 48 && options.boundsInRoot.height >= 48)
                val title = scene.nodes().single { it.hasText("Studio workstation") }.boundsInRoot.center
                scene.sendPointerEvent(PointerEventType.Press, title, type = PointerType.Touch)
                scene.sendPointerEvent(PointerEventType.Release, title, type = PointerType.Touch)
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
                assertEquals(1, connections, "The identity area must connect")
                val point = options.boundsInRoot.center
                scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
                scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
                val deadline = System.nanoTime() + 500_000_000L
                while (scene.nodes().none { it.hasText("Remove computer") } && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                    Snapshot.sendApplyNotifications()
                    scene.render(System.nanoTime())
                }
                assertTrue(scene.nodes().any { it.hasText("Remove computer") }, "Management menu must open")
                assertEquals(1, connections, "Opening management must not connect again")
            } finally {
                scene.close()
            }
        }
    }
}
