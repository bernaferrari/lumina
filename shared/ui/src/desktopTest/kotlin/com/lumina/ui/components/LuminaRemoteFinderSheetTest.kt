package com.lumina.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.RemoteDirShortcut
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.ui.res.Res
import com.lumina.ui.res.cancel
import com.lumina.ui.res.common_home
import com.lumina.ui.res.ui_go_up_25874e
import com.lumina.ui.res.ui_loading_remote_folder_afcf62
import com.lumina.ui.res.ui_refresh_56e3ba
import com.lumina.ui.res.ui_remote_files_86ff18
import com.lumina.ui.res.ui_upload_here_d075c2
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class LuminaRemoteFinderSheetTest {
    @Test
    fun refreshAndNavigationKeepTheCurrentFolderStillWhileItsReplyIsPending() {
        for (navigate in listOf(false, true)) {
            Fixture().use { fixture ->
                fixture.draw()
                val controlsBefore = fixture.controlBounds()
                val viewportBefore = fixture.viewportBounds()
                val fileBefore = fixture.buttonText("notes.txt").boundsInRoot
                val folderBefore = fixture.buttonText("Projects").boundsInRoot
                fixture.tap(if (navigate) fixture.buttonText("Projects") else fixture.buttonNamed(l10n(Res.string.ui_refresh_56e3ba)))
                assertTrue(fixture.loading)
                assertEquals(controlsBefore, fixture.controlBounds(), "A slow reply cannot move the header or folder controls")
                assertEquals(viewportBefore, fixture.viewportBounds(), "The current file viewport must remain on screen")
                assertEquals(fileBefore, fixture.buttonText("notes.txt").boundsInRoot)
                assertEquals(folderBefore, fixture.buttonText("Projects").boundsInRoot)
                val requestsBeforeStaleClicks = fixture.requests.toList()
                for (node in listOf(
                    fixture.buttonText("notes.txt"),
                    fixture.buttonText("Projects"),
                    fixture.buttonText(l10n(Res.string.common_home)),
                    fixture.buttonNamed(l10n(Res.string.ui_go_up_25874e)),
                    fixture.buttonNamed(l10n(Res.string.ui_refresh_56e3ba)),
                    fixture.buttonNamed(l10n(Res.string.ui_upload_here_d075c2)),
                )) {
                    assertTrue(node.config.contains(SemanticsProperties.Disabled), "Old folder actions must wait for the current reply")
                    fixture.tap(node)
                }
                assertEquals(requestsBeforeStaleClicks, fixture.requests)
                assertTrue(fixture.downloads.isEmpty(), "Clicking a stale file while loading cannot start a download")
                assertEquals(0, fixture.uploads)
                fixture.loading = false
                fixture.draw()
                assertEquals(controlsBefore, fixture.controlBounds())
                assertEquals(viewportBefore, fixture.viewportBounds())
                assertFalse(fixture.buttonText("notes.txt").config.contains(SemanticsProperties.Disabled))
                fixture.tap(fixture.buttonText("notes.txt"))
                assertEquals(
                    listOf("/home/ber/Documents/notes.txt"),
                    fixture.downloads,
                    "A completed reply restores ordinary file interaction",
                )
            }
        }
    }

    @Test
    fun firstFolderLoadingRemainsBoundedAndCanBeDismissedInANarrowWindow() {
        Fixture(width = 390, height = 600, fontScale = 1.5f, initialListing = null).use { fixture ->
            fixture.draw()
            val loadingText = fixture.text(l10n(Res.string.ui_loading_remote_folder_afcf62)).boundsInRoot
            assertTrue(loadingText.width > 0 && loadingText.height > 0)
            assertTrue(loadingText.left >= 0 && loadingText.right <= 390)
            assertTrue(loadingText.top >= 0 && loadingText.bottom <= 600)
            assertTrue(fixture.downloads.isEmpty())
            val dismiss = fixture.buttonNamed(l10n(Res.string.cancel))
            assertFalse(dismiss.config.contains(SemanticsProperties.Disabled))
            fixture.tap(dismiss)
            assertEquals(1, fixture.dismissals)
        }
    }

    private class Fixture(
        width: Int = 1280,
        height: Int = 800,
        fontScale: Float = 1f,
        initialListing: RemoteDirectoryListing? = currentFolder(),
    ) : AutoCloseable {
        var loading by mutableStateOf(initialListing == null)
        val requests = mutableListOf<String>()
        val downloads = mutableListOf<String>()
        var uploads = 0
        var dismissals = 0
        private val scene = ImageComposeScene(width, height, Density(1f, fontScale)) {
            LuminaTheme {
                Box(Modifier.fillMaxSize()) {
                    LuminaRemoteFinderSheet(
                        visible = true,
                        loading = loading,
                        listing = initialListing,
                        onDismiss = { dismissals++ },
                        onRefresh = {
                            requests += "refresh"
                            loading = true
                        },
                        onNavigateUp = {
                            requests += "up"
                            loading = true
                        },
                        onOpenPath = {
                            requests += it
                            loading = true
                        },
                        onDownloadFile = { downloads += it.path },
                        onUploadHere = { uploads++ },
                    )
                }
            }
        }
        private var frameTime = System.nanoTime()

        fun draw() {
            repeat(4) {
                Snapshot.sendApplyNotifications()
                frameTime += 16_666_667L
                scene.render(frameTime).close()
            }
        }

        fun tap(node: SemanticsNode) {
            val point = node.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
        }

        private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        private fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        private fun hasText(node: SemanticsNode, label: String) = descendants(node).any {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }
        fun text(label: String) = nodes().single {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true
        }
        fun buttonText(label: String) = nodes().single {
            it.config.getOrNull(SemanticsActions.OnClick) != null && hasText(it, label)
        }
        fun buttonNamed(label: String) = nodes().single { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                }
        }
        fun controlBounds() = mapOf(
            "title" to text(l10n(Res.string.ui_remote_files_86ff18)).boundsInRoot,
            "up" to buttonNamed(l10n(Res.string.ui_go_up_25874e)).boundsInRoot,
            "refresh" to buttonNamed(l10n(Res.string.ui_refresh_56e3ba)).boundsInRoot,
            "upload" to buttonNamed(l10n(Res.string.ui_upload_here_d075c2)).boundsInRoot,
            "shortcut" to buttonText(l10n(Res.string.common_home)).boundsInRoot,
        )
        fun viewportBounds(): Rect = nodes().filter {
            it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null && hasText(it, "notes.txt")
        }.minBy { it.boundsInRoot.height }.boundsInRoot
        override fun close() = scene.close()
    }
}

private fun currentFolder() = RemoteDirectoryListing(
    currentPath = "/home/ber/Documents",
    parentPath = "/home/ber",
    entries = listOf(
        RemoteFileEntry("Projects", "/home/ber/Documents/Projects", true, 0),
        RemoteFileEntry("notes.txt", "/home/ber/Documents/notes.txt", false, 4_096),
        RemoteFileEntry("photo.png", "/home/ber/Documents/photo.png", false, 812_000),
    ),
    shortcuts = listOf(RemoteDirShortcut("home", "Home", "/home/ber")),
)
