package com.lumina.ui.components.session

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
import com.lumina.ui.platform.ReceivedFileHistoryEntry
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_saving
import com.lumina.ui.res.ui_cancel_save_766fb0
import com.lumina.ui.res.ui_received_files_0d5314
import com.lumina.ui.res.ui_remove_from_history_5c3f6c
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Actual modal layout and pointer dispatch; receipt authority and OS Save have separate gates. */
@OptIn(ExperimentalComposeUiApi::class)
class ReceivedFilesHistoryDialogTest {
    @Test
    fun narrowBusyHistoryAtLargeFontRetainsVisibleSeparateFullSizeActions() {
        Fixture().use { fixture ->
            val actions =
                listOf(
                    fixture.button(l10n(Res.string.ui_cancel_save_766fb0)),
                    fixture.button(l10n(Res.string.session_saving)),
                    fixture.removeButton(),
                )
            for (action in actions) {
                val bounds = action.boundsInRoot
                assertTrue(bounds.width >= 48f && bounds.height >= 48f, "History actions retain 48dp targets: $bounds")
                assertTrue(bounds.left >= 0f && bounds.right <= 320f, "History actions remain within the narrow window: $bounds")
                assertTrue(bounds.top >= 0f && bounds.bottom <= 640f, "History actions remain within the dialog viewport: $bounds")
            }
            for (first in actions.indices) {
                for (second in first + 1 until actions.size) {
                    assertTrue(
                        !actions[first].boundsInRoot.overlaps(actions[second].boundsInRoot),
                        "History actions have distinct pointer targets",
                    )
                }
            }
            assertTrue(fixture.button(l10n(Res.string.session_saving)).config.contains(SemanticsProperties.Disabled))
        }
    }

    @Test
    fun narrowBusyHistoryPointerHitsCancelAndRemoveWithoutStartingAnotherSave() {
        Fixture().use { fixture ->
            fixture.tap(fixture.button(l10n(Res.string.session_saving)))
            assertTrue(fixture.actions.isEmpty(), "The disabled Save action cannot start another picker")
            fixture.tap(fixture.button(l10n(Res.string.ui_cancel_save_766fb0)))
            assertEquals(listOf("cancel:received-test-token"), fixture.actions)
            fixture.tap(fixture.removeButton())
            assertEquals(
                listOf("cancel:received-test-token", "remove:received-test-token"),
                fixture.actions,
                "Each actual pointer hit reaches only its intended receipt action",
            )
            assertEquals(0, fixture.dismissals, "Receipt actions must not hit the modal’s header close button")
        }
    }

    private class Fixture : AutoCloseable {
        val actions = mutableListOf<String>()
        var dismissals = 0
        private var frameTime = System.nanoTime()
        val scene = ImageComposeScene(320, 640, Density(1f, 1.5f)) {
            LuminaTheme {
                ReceivedFilesHistoryDialog(
                    entries = listOf(
                        ReceivedFileHistoryEntry("received-test-token", "office", "Office computer", "Résumé notes.txt", 150_031),
                    ),
                    exportingTokens = setOf("received-test-token"),
                    onSave = { actions += "save:$it" },
                    onCancelSave = { actions += "cancel:$it" },
                    onDismissFile = { actions += "remove:$it" },
                    onClose = { dismissals++ },
                )
            }
        }

        init {
            draw()
        }
        private fun draw() {
            repeat(8) {
                Snapshot.sendApplyNotifications()
                frameTime += 16_666_667L
                scene.render(frameTime).close()
            }
        }
        private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        private fun dialogNodes() = scene.semanticsOwners.map { descendants(it.rootSemanticsNode) }.single { nodes ->
            nodes.any {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == l10n(Res.string.ui_received_files_0d5314) } ==
                    true
            }
        }
        fun button(label: String) = dialogNodes().single { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true }
        }
        fun removeButton() = dialogNodes().single { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.ui_remove_from_history_5c3f6c)) ==
                        true
                }
        }
        fun tap(node: SemanticsNode) {
            scene.sendPointerEvent(PointerEventType.Press, node.boundsInRoot.center, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, node.boundsInRoot.center, type = PointerType.Touch)
            draw()
        }
        override fun close() = scene.close()
    }
}
