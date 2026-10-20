package com.lumina.ui.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.res.Res
import com.lumina.ui.res.cancel
import com.lumina.ui.res.ui_save_to_device_eaf8bd
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real shared Compose pointer interactions; OS picker/copy callbacks require platform gates. */
@OptIn(ExperimentalComposeUiApi::class)
class ReceivedFileDialogTest {
    @Test
    fun saveChoiceShowsFriendlyNameAndProgressWithOneCancellableAction() {
        var copying by mutableStateOf(false)
        var cancelling by mutableStateOf(false)
        val actions = mutableListOf<String>()
        val scene = ImageComposeScene(640, 480, Density(1f)) {
            LuminaTheme {
                if (copying) {
                    ReceivedFileSaveDialog("Résumé notes.txt", 0.37f, cancelling) {
                        cancelling = true
                        actions += "cancel"
                    }
                } else {
                    ReceivedFileActionsDialog("Résumé notes.txt", onSave = {
                        actions += "save"
                        copying = true
                    }, onShare = { actions += "share" }, onCancel = { actions += "cancel" })
                }
            }
        }
        try {
            var time = System.nanoTime()
            fun draw() {
                repeat(4) {
                    Snapshot.sendApplyNotifications()
                    time += 16_666_667L
                    scene.render(time)
                }
            }
            fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
            fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            fun button(text: String) = nodes().single { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    descendants(node).any {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == text } == true
                    }
            }
            fun tap(node: SemanticsNode) {
                scene.sendPointerEvent(PointerEventType.Press, node.boundsInRoot.center, type = PointerType.Touch)
                scene.sendPointerEvent(PointerEventType.Release, node.boundsInRoot.center, type = PointerType.Touch)
                draw()
            }
            draw()
            assertTrue(
                nodes().any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == "Résumé notes.txt" } ==
                        true
                },
            )
            tap(button(l10n(Res.string.ui_save_to_device_eaf8bd)))
            assertEquals(listOf("save"), actions)
            assertTrue(nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == "37%" } == true })
            val cancel = button(l10n(Res.string.cancel))
            assertTrue(cancel.boundsInRoot.height >= 48f)
            tap(cancel)
            assertEquals(listOf("save", "cancel"), actions)
            assertTrue(button(l10n(Res.string.cancel)).config.contains(SemanticsProperties.Disabled))
            tap(button(l10n(Res.string.cancel)))
            assertEquals(listOf("save", "cancel"), actions)
        } finally {
            scene.close()
        }
    }
}
