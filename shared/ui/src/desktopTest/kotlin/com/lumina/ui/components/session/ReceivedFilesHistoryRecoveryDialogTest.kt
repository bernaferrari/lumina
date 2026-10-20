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
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_finishing
import com.lumina.ui.res.received_files_load_failed
import com.lumina.ui.res.received_files_loading
import com.lumina.ui.res.session_save_file
import com.lumina.ui.res.session_try_again_2
import com.lumina.ui.res.ui_no_received_files_260dc5
import com.lumina.ui.res.ui_received_files_0d5314
import com.lumina.ui.res.ui_remove_from_history_5c3f6c
import com.lumina.ui.res.ui_some_downloads_didn_t_finish_8084f8
import com.lumina.ui.testing.l10n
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
            assertTrue(fixture.hasText(l10n(Res.string.received_files_load_failed)))
            assertFalse(fixture.hasText(l10n(Res.string.ui_no_received_files_260dc5)))
            fixture.tap(fixture.button(l10n(Res.string.session_try_again_2)))
            assertEquals(listOf("recover"), fixture.actions)
            fixture.update(ReceivedCatalogRecovery(loading = true))
            assertTrue(fixture.hasText(l10n(Res.string.received_files_loading)))
            assertFalse(fixture.hasText(l10n(Res.string.ui_no_received_files_260dc5)))
            assertFalse(fixture.hasButton("Try again"), "Loading is distinct from a failed list")
        }
    }

    @Test
    fun firstDownloadThatNeedsFinishingShowsRetryRatherThanAnIndefiniteProgressState() {
        Fixture(ReceivedCatalogRecovery(loading = false, pendingCount = 1, retryableCount = 1)).use { fixture ->
            assertTrue(fixture.hasText(l10n(Res.string.ui_some_downloads_didn_t_finish_8084f8)))
            assertFalse(fixture.hasText(l10n(Res.string.msg_finishing, "1 downloads")))
            fixture.assertVisibleTarget(fixture.button(l10n(Res.string.session_try_again_2)))
            fixture.tap(fixture.button(l10n(Res.string.session_try_again_2)))
            assertEquals(listOf("retry-finishing"), fixture.actions)
            fixture.update(ReceivedCatalogRecovery(loading = false, pendingCount = 1, retryableCount = 0))
            assertTrue(fixture.hasText(l10n(Res.string.msg_finishing, "1 downloads")))
            assertFalse(fixture.hasButton("Try again"))
            fixture.update(ReceivedCatalogRecovery(loading = false))
            assertTrue(fixture.hasText(l10n(Res.string.ui_no_received_files_260dc5)))
            assertEquals(0, fixture.dismissals)
        }
    }

    @Test
    fun retryableFinishingKeepsExistingReceiptActionsVisibleAndRoutesOnlyTheActualWorkerRetry() {
        Fixture(
            ReceivedCatalogRecovery(loading = false, pendingCount = 2, retryableCount = 2),
            listOf(ReceivedFileHistoryEntry("fresh-token", "", "Computer", "notes.txt", 3)),
        ).use { fixture ->
            val retry = fixture.button(l10n(Res.string.session_try_again_2))
            val save = fixture.button(l10n(Res.string.session_save_file))
            val remove = fixture.removeButton()
            listOf(retry, save, remove).forEach(fixture::assertVisibleTarget)
            assertFalse(retry.boundsInRoot.overlaps(save.boundsInRoot))
            assertFalse(retry.boundsInRoot.overlaps(remove.boundsInRoot))
            fixture.tap(retry)
            assertEquals(listOf("retry-finishing"), fixture.actions)
            fixture.update(ReceivedCatalogRecovery(loading = true))
            assertTrue(fixture.hasText("notes.txt"), "A recovery indicator does not erase an already received file")
            assertFalse(fixture.hasButton("Try again"))
            fixture.tap(fixture.button(l10n(Res.string.session_save_file)))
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
            nodes.any {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == l10n(Res.string.ui_received_files_0d5314) } ==
                    true
            }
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
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.ui_remove_from_history_5c3f6c)) ==
                        true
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
