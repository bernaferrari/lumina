package com.lumina.ui.components.session

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionAsset
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.ui.res.Res
import com.lumina.ui.res.continue_label
import com.lumina.ui.res.session_browse
import com.lumina.ui.res.session_loading_apps_and_commands
import com.lumina.ui.res.session_session_tools
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class CompanionMenuDialogTest {
    @Test fun visibleIconsLoadWithoutBlockingClicksOrMovingRows() {
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        val rows = (1..40).map { index ->
            DesktopCompanionMenuItem(
                "app$index",
                label = "App $index",
                icon = DesktopCompanionAsset("app_icon", "image/png", "", 1, 1, index.toString(16).padStart(40, '0')),
                action = DesktopCompanionAction("menu_action", "launch.$index"),
            )
        }
        val release = CompletableDeferred<Unit>()
        val requested = mutableListOf<List<String>>()
        val actions = mutableListOf<DesktopCompanionAction>()
        val loader: CompanionIconLoader = { hashes ->
            requested += hashes
            release.await()
            Result.success(hashes.map { DesktopCompanionAsset("app_icon", "image/png", png, 1, 1, it) })
        }
        val scene = ImageComposeScene(440, 340, Density(1f)) {
            LuminaTheme {
                CompanionMenu(
                    rows,
                    true,
                    androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
                    androidx.compose.material3.MaterialTheme.colorScheme.primary,
                    actions::add,
                    onLoadIcons = loader,
                    onDismiss = {},
                )
            }
        }
        try {
            scene.settle()
            assertTrue(requested.isNotEmpty(), "Mounted menu rows must request their icon references")
            assertTrue(requested.all { it.size <= 8 })
            assertTrue(requested.flatten().distinct().size < rows.size, "Offscreen catalog icons must stay unloaded")
            val before = scene.nodes().single { it.named("Run App 1") }.boundsInRoot
            scene.click("Run App 1")
            assertEquals(listOf(rows.first().action), actions, "An icon request must never block an advertised action")
            release.complete(Unit)
            scene.settle()
            assertEquals(before, scene.nodes().single { it.named("Run App 1") }.boundsInRoot)
        } finally {
            release.complete(Unit)
            scene.close()
        }
    }

    private val editor = DesktopCompanionAction("menu_action", "launch.editor")
    private val browser = DesktopCompanionAction("menu_action", "launch.browser")
    private val menu = listOf(
        DesktopCompanionMenuItem("apps", label = "Apps"),
        DesktopCompanionMenuItem("editor", "apps", "Editor", action = editor),
        DesktopCompanionMenuItem("browser", "apps", "Browser", action = browser),
        DesktopCompanionMenuItem("help", label = "Help", action = DesktopCompanionAction("menu_action", "open.help")),
    )

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.named(name: String) = config.getOrNull(SemanticsProperties.ContentDescription)?.contains(name) == true
    private fun ImageComposeScene.settle() {
        repeat(3) {
            Snapshot.sendApplyNotifications()
            render(System.nanoTime())
        }
    }
    private fun ImageComposeScene.click(name: String) {
        val center = nodes().single { it.named(name) }.boundsInRoot.center
        sendPointerEvent(PointerEventType.Press, center, type = PointerType.Mouse)
        sendPointerEvent(PointerEventType.Release, center, type = PointerType.Mouse)
        settle()
    }
    private fun ImageComposeScene.key(key: Key) {
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        settle()
    }

    @Test fun initialMenuLoadingBecomesClickableWithoutClosingOrLosingSearch() {
        val actions = mutableListOf<DesktopCompanionAction>()
        var ready by mutableStateOf(false)
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                FineControlToolPanel(1280.dp, 720.dp, {}) {
                    CompanionMenu(
                        if (ready) menu else emptyList(),
                        true,
                        androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
                        androidx.compose.material3.MaterialTheme.colorScheme.primary,
                        actions::add,
                        loading = !ready,
                        onDismiss = {},
                    )
                }
            }
        }
        fun texts() = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
        try {
            scene.settle()
            assertTrue(l10n(Res.string.session_loading_apps_and_commands) in texts())
            assertFalse(texts().any { it.contains("no menu items") })
            scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Browser"))
            scene.settle()
            ready = true
            scene.settle()
            assertFalse(l10n(Res.string.session_loading_apps_and_commands) in texts())
            assertFalse(scene.nodes().any { it.named("Run Editor") }, "Search survives catalog readiness")
            scene.click("Run Browser")
            assertEquals(listOf(browser), actions)
        } finally {
            scene.close()
        }
    }

    @Test fun compactDialogPointerRowsNavigateAndInvokeExactlyOnce() {
        val actions = mutableListOf<DesktopCompanionAction>()
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                FineControlToolPanel(1280.dp, 720.dp, {}) {
                    CompanionMenu(
                        menu,
                        true,
                        androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
                        androidx.compose.material3.MaterialTheme.colorScheme.primary,
                        actions::add,
                        onDismiss = {},
                    )
                }
            }
        }
        try {
            scene.settle()
            val bounds = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.PaneTitle) == l10n(Res.string.session_session_tools)
            }.boundsInRoot
            assertTrue(bounds.height < 340f, "A two-row menu should wrap its content, not reserve a tall blank panel: $bounds")
            scene.click(l10n(Res.string.session_browse, "Apps"))
            assertTrue(actions.isEmpty(), "Folder navigation is local")
            assertTrue(scene.nodes().any { it.named("Run Editor") })
            scene.click("Run Editor")
            assertEquals(listOf(editor), actions, "One pointer click must send one advertised action")
        } finally {
            scene.close()
        }
    }

    @Test fun searchEnterInvokesResultAndEscapeReturnsThroughSearchFolderThenDialog() {
        val actions = mutableListOf<DesktopCompanionAction>()
        var dismissed = 0
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                FineControlToolPanel(1280.dp, 720.dp, { dismissed++ }) {
                    CompanionMenu(
                        menu,
                        true,
                        androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
                        androidx.compose.material3.MaterialTheme.colorScheme.primary,
                        actions::add,
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }
        try {
            scene.settle()
            scene.click(l10n(Res.string.session_browse, "Apps"))
            scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Browser"))
            scene.settle()
            scene.key(Key.Enter)
            assertEquals(listOf(browser), actions)
            scene.key(Key.Escape)
            assertEquals(0, dismissed, "Escape clears the local search first")
            assertTrue(scene.nodes().any { it.named("Run Editor") })
            scene.key(Key.Escape)
            assertEquals(0, dismissed, "Escape returns to the menu root before closing")
            assertTrue(scene.nodes().any { it.named(l10n(Res.string.session_browse, "Apps")) })
            scene.key(Key.Escape)
            assertEquals(1, dismissed)
        } finally {
            scene.close()
        }
    }

    @Test fun destructiveConfirmationCannotRunAChangedHostAction() {
        val actions = mutableListOf<DesktopCompanionAction>()
        val shutdown = DesktopCompanionAction("menu_action", "system.shutdown")
        var items by mutableStateOf(listOf(DesktopCompanionMenuItem("shutdown", label = "Shutdown", action = shutdown)))
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                FineControlToolPanel(1280.dp, 720.dp, {}) {
                    CompanionMenu(
                        items,
                        true,
                        androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
                        androidx.compose.material3.MaterialTheme.colorScheme.primary,
                        actions::add,
                        onDismiss = {},
                    )
                }
            }
        }
        try {
            scene.settle()
            scene.click("Run Shutdown")
            assertTrue(actions.isEmpty(), "Opening a destructive confirmation must not run its action")
            items = items.map { it.copy(action = DesktopCompanionAction("menu_action", "system.reboot")) }
            scene.settle()
            val continueButton = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == l10n(Res.string.continue_label) } == true &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            assertNotNull(continueButton.config.getOrNull(SemanticsProperties.Disabled))
            val center = continueButton.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, center, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, center, type = PointerType.Mouse)
            scene.settle()
            assertTrue(actions.isEmpty(), "A changed host action must not reuse the old confirmation")
        } finally {
            scene.close()
        }
    }
}
