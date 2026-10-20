package com.lumina.ui.components

import androidx.compose.material3.Text
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.lumina.ui.res.Res
import com.lumina.ui.res.ui_copy_link_dbf362
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class SharedDialogSurfacesTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        render(System.nanoTime())
    }
    private fun ImageComposeScene.button(label: String) = nodes().first { node ->
        node.config.getOrNull(SemanticsActions.OnClick) != null &&
            descendants(node).any {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
            }
    }

    @Test fun confirmationFooterStaysVisibleAndDispatchesOnlyTheChosenActionOnce() {
        for (confirm in listOf(false, true)) {
            var confirmations = 0
            var dismissals = 0
            val scene = ImageComposeScene(390, 500, Density(1f, 1.5f)) {
                LuminaTheme {
                    LuminaExpressiveDialog(true, {
                        dismissals++
                    }, "Remove computer?", confirmLabel = "Remove", onConfirm = { confirmations++ }) {
                        Text("This removes its saved connection. ".repeat(30))
                    }
                }
            }
            try {
                scene.draw()
                val button = scene.button(if (confirm) "Remove" else "Cancel")
                assertTrue(button.boundsInRoot.height >= 48f)
                assertTrue(button.boundsInRoot.bottom <= 500f)
                assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null })
                val action = button.config[SemanticsActions.OnClick].action!!
                action.invoke()
                action.invoke()
                assertEquals(if (confirm) 1 else 0, confirmations)
                assertEquals(if (confirm) 0 else 1, dismissals)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun invitationCopiesOneShareableLinkWithFixedDismissal() {
        val copied = mutableListOf<String>()
        var dismissals = 0
        val scene = ImageComposeScene(390, 520, Density(1f, 1.5f)) {
            LuminaTheme {
                LuminaInvitationSheet(true, "lumina://connect?example", "https://example.test/share", false, copied::add, { dismissals++ })
            }
        }
        try {
            scene.draw()
            assertTrue(
                scene.nodes().none { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Copy app link" } == true },
                "One link, not two to choose between",
            )
            val copy = scene.button(l10n(Res.string.ui_copy_link_dbf362))
            assertTrue(copy.boundsInRoot.height >= 48f)
            assertTrue(copy.boundsInRoot.bottom <= 520f)
            copy.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(listOf("https://example.test/share"), copied)
            assertEquals(0, dismissals, "Copying keeps the invitation open; the close button dismisses it")
        } finally {
            scene.close()
        }
    }
}
