package com.lumina.ui.components.session

import androidx.compose.runtime.mutableStateOf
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
import com.lumina.engine.files.ReceivedCatalogRecovery
import com.lumina.ui.platform.ReceivedFileHistoryEntry
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Actual narrow modal and pointer dispatch; native authentication and disk restart have separate gates. */
@OptIn(ExperimentalComposeUiApi::class)
class ReceivedFilesHistoryRecoveryDialogTest {
    @Test
    fun anUnreadableEmptyListShowsLocalRecoveryInsteadOfClaimingThereAreNoFiles() {
        Fixture(
            ReceivedCatalogRecovery(
                loading = false,
                error = "Couldn’t load the list of received files. The files themselves are safe in the received folder.",
            ),
        ).use { fixture ->
            assertTrue(fixture.hasText("Couldn’t load received files"))
            assertFalse(fixture.hasText("No received files"))
            fixture.tap(fixture.button("Try again"))
            assertEquals(listOf("recover"), fixture.actions)
            fixture.update(ReceivedCatalogRecovery(loading = true))
            assertTrue(fixture.hasText("Loading received files…"))
            assertFalse(fixture.hasText("No received files"))
            assertFalse(fixture.hasButton("Try again"), "Loading is distinct from a failed list")
        }
    }

    @Test
    fun firstDownloadThatNeedsFinishingShowsRetryRatherThanAnIndefiniteProgressState() {
        Fixture(ReceivedCatalogRecovery(loading = false, pendingCount = 1, retryableCount = 1)).use { fixture ->
            assertTrue(fixture.hasText("Some downloads didn’t finish"))
            assertFalse(fixture.hasText("Finishing 1 downloads…"))
            fixture.assertVisibleTarget(fixture.button("Try again"))
            fixture.tap(fixture.button("Try again"))
            assertEquals(listOf("retry-finishing"), fixture.actions)
            fixture.update(ReceivedCatalogRecovery(loading = false, pendingCount = 1, retryableCount = 0))
            assertTrue(fixture.hasText("Finishing 1 downloads…"))
            assertFalse(fixture.hasButton("Try again"))
            fixture.update(ReceivedCatalogRecovery(loading = false))
            assertTrue(fixture.hasText("No received files"))
            assertEquals(0, fixture.dismissals)
        }
    }

    @Test
    fun retryableFinishingKeepsExistingReceiptActionsVisibleAndRoutesOnlyTheActualWorkerRetry() {
        Fixture(
            ReceivedCatalogRecovery(loading = false, pendingCount = 2, retryableCount = 2),
            listOf(ReceivedFileHistoryEntry("fresh-token", "", "Computer", "notes.txt", 3)),
        ).use { fixture ->
            val retry = fixture.button("Try again")
            val save = fixture.button("Save file…")
            val remove = fixture.removeButton()
            listOf(retry, save, remove).forEach(fixture::assertVisibleTarget)
            assertFalse(retry.boundsInRoot.overlaps(save.boundsInRoot))
            assertFalse(retry.boundsInRoot.overlaps(remove.boundsInRoot))
            fixture.tap(retry)
            assertEquals(listOf("retry-finishing"), fixture.actions)
            fixture.update(ReceivedCatalogRecovery(loading = true))
            assertTrue(fixture.hasText("notes.txt"), "A recovery indicator does not erase an already received file")
            assertFalse(fixture.hasButton("Try again"))
            fixture.tap(fixture.button("Save file…"))
            assertEquals(listOf("retry-finishing", "save:fresh-token"), fixture.actions)
            assertEquals(0, fixture.dismissals)
        }
    }

    private class Fixture(initial: ReceivedCatalogRecovery, entries: List<ReceivedFileHistoryEntry> = emptyList()) : AutoCloseable {
        private val recovery = mutableStateOf(initial)
        val actions = mutableListOf<String>()
        var dismissals = 0
        private var frameTime = System.nanoTime()
        private val scene = ImageComposeScene(320, 640, Density(1f, 1.5f)) {
            LuminaTheme {
                ReceivedFilesHistoryDialog(
                    entries = entries,
                    exportingTokens = emptySet(),
                    onSave = { actions += "save:$it" },
                    onCancelSave = { actions += "cancel:$it" },
                    onDismissFile = { actions += "remove:$it" },
                    recovery = recovery.value,
                    onRecover = { actions += "recover" },
                    onRetryFinishing = { actions += "retry-finishing" },
                    onClose = { dismissals++ },
                )
            }
        }

        init {
            draw()
        }
        fun update(value: ReceivedCatalogRecovery) {
            recovery.value = value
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
            nodes.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Received files" } == true }
        }
        fun hasText(label: String) = dialogNodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
        }
        fun hasButton(label: String) = dialogNodes().any { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true }
        }
        fun button(label: String) = dialogNodes().single { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true }
        }
        fun removeButton() = dialogNodes().single { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Remove from history") == true
                }
        }
        fun assertVisibleTarget(node: SemanticsNode) {
            val bounds = node.boundsInRoot
            assertTrue(bounds.width >= 48f && bounds.height >= 48f, "Actual actions retain full 48dp targets: $bounds")
            assertTrue(bounds.left >= 0f && bounds.right <= 320f, "Actions fit the narrow window: $bounds")
            assertTrue(bounds.top >= 0f && bounds.bottom <= 640f, "Actions remain inside the dialog viewport: $bounds")
        }
        fun tap(node: SemanticsNode) {
            scene.sendPointerEvent(PointerEventType.Press, node.boundsInRoot.center, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, node.boundsInRoot.center, type = PointerType.Touch)
            draw()
        }
        override fun close() = scene.close()
    }
}
