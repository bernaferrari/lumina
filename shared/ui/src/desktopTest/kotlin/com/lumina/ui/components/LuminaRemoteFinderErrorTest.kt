package com.lumina.ui.components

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
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.ui.res.Res
import com.lumina.ui.res.common_couldn_t_open_folder
import com.lumina.ui.res.ui_dismiss_48845b
import com.lumina.ui.res.ui_remote_files_86ff18
import com.lumina.ui.res.ux_try_again
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class LuminaRemoteFinderErrorTest {
    @Test fun folderRetryKeepsItsErrorSurfaceStillAndCannotSubmitAgainWhileWaiting() {
        var loading by mutableStateOf(false)
        var refreshes = 0
        val scene = ImageComposeScene(1280, 800, Density(1f)) {
            LuminaTheme {
                LuminaRemoteFinderSheet(
                    visible = true,
                    loading = loading,
                    listing = RemoteDirectoryListing(
                        currentPath = "/current",
                        parentPath = "/",
                        error = "Couldn’t open this folder. Try again or choose another folder.",
                    ),
                    onDismiss = {},
                    onRefresh = {
                        refreshes++
                        loading = true
                    },
                    onNavigateUp = {}, onOpenPath = {}, onDownloadFile = {}, onUploadHere = {},
                )
            }
        }
        var frameTime = System.nanoTime()
        fun draw() {
            repeat(4) {
                Snapshot.sendApplyNotifications()
                frameTime += 1_000_000_000L
                scene.render(frameTime).close()
            }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        fun texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
        fun button(label: String) = nodes().single { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
                }
        }
        fun text(label: String) = nodes().single {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }
        fun bounds() = mapOf(
            "panel_title" to text(l10n(Res.string.ui_remote_files_86ff18)).boundsInRoot,
            "error_title" to text(l10n(Res.string.common_couldn_t_open_folder)).boundsInRoot,
            "retry" to button(l10n(Res.string.ux_try_again)).boundsInRoot,
            "dismiss" to button(l10n(Res.string.ui_dismiss_48845b)).boundsInRoot,
        )
        fun tap(node: SemanticsNode) {
            val point = node.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
        }
        try {
            draw()
            assertFalse(
                texts().any {
                    "find devices" in it || "Wi‑Fi" in it || "9-digit" in it
                },
                "Remote folders cannot show discovery troubleshooting",
            )
            val before = bounds()
            tap(button(l10n(Res.string.ux_try_again)))
            assertEquals(1, refreshes)
            assertTrue(loading)
            assertEquals(before, bounds(), "Retry must retain the error surface and button positions while waiting")
            assertTrue(button(l10n(Res.string.ux_try_again)).config.contains(SemanticsProperties.Disabled))
            tap(button(l10n(Res.string.ux_try_again)))
            assertEquals(1, refreshes, "A pending directory retry cannot submit another request")
            loading = false
            draw()
            assertEquals(before, bounds())
            assertFalse(button(l10n(Res.string.ux_try_again)).config.contains(SemanticsProperties.Disabled))
            tap(button(l10n(Res.string.ux_try_again)))
            assertEquals(2, refreshes, "A settled request restores manual retry")
        } finally {
            scene.close()
        }
    }
}
