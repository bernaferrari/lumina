package com.lumina.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
import com.lumina.engine.protocol.*
import com.lumina.ui.res.Res
import com.lumina.ui.res.companion_deck_layout_content_description
import com.lumina.ui.res.menu_open_item
import com.lumina.ui.res.session_omarchy_menu
import com.lumina.ui.res.session_previous_workspace
import com.lumina.ui.res.ui_pinned_f93121
import com.lumina.ui.res.ui_run_on_the_computer_in_one_tap_9bb48c
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteThemes
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.*

/** Real Compose measurement and semantics at phone sizes, without a network host. */
@OptIn(ExperimentalComposeUiApi::class)
class CompanionDeckLayoutTest {
    private val snapshot = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        videoEnabled = false,
        workspaces = listOf(DesktopCompanionWorkspace(1, "1", true, 1)),
        menu = listOf(DesktopCompanionMenuItem("apps", label = "Apps")),
        shortcuts = listOf(
            "workspace_previous" to "Previous workspace",
            "workspace_next" to "Next workspace",
            "fullscreen" to "Toggle fullscreen",
            "floating" to "Toggle floating",
            "menu" to "Open Omarchy menu",
            "theme_menu" to "Open theme menu",
        )
            .map { (id, label) -> DesktopCompanionShortcut("semantic:$id", label, "") },
    )

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { nodes(it.rootSemanticsNode) }
    private fun SemanticsNode.hasLabel(label: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
    private fun ImageComposeScene.draw(name: String) {
        Snapshot.sendApplyNotifications()
        val image = render()
        val file = File("build/outputs/deck-orientation/$name.png")
        file.parentFile.mkdirs()
        file.writeBytes(image.encodeToData()!!.bytes)
    }

    @Test
    fun starterCommandsExposeButtonRolesWithTheirVisibleLabels() {
        val seven = snapshot.copy(shortcuts = snapshot.shortcuts + DesktopCompanionShortcut("semantic:scratchpad", "Toggle scratchpad", ""))
        val scene = ImageComposeScene(640, 400, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionActionDeck(seven, emptyList(), enabled = true, onInvoke = {}, onToggle = {}, compactHeight = 400.dp)
            }
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            seven.shortcuts.forEach { shortcut ->
                val pad = scene.nodes().single {
                    it.hasLabel(shortcut.label) && it.config.getOrNull(SemanticsActions.OnClick) != null
                }
                assertEquals(Role.Button, pad.config.getOrNull(SemanticsProperties.Role), "${shortcut.label} must be announced as a button")
                assertTrue(pad.boundsInRoot.width >= 48f && pad.boundsInRoot.height >= 48f)
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun unavailableCommandsRetainButtonRolesAndTheirDisabledExplanation() {
        val scene = ImageComposeScene(640, 400, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionActionDeck(
                    snapshot,
                    emptyList(),
                    enabled = false,
                    onInvoke = {},
                    onToggle = {},
                    compactHeight = 400.dp,
                    unavailableReason = "Fixture control is unavailable",
                )
            }
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            snapshot.shortcuts.forEach { shortcut ->
                val pad = scene.nodes().single {
                    it.hasLabel(shortcut.label) && it.config.getOrNull(SemanticsActions.OnClick) != null
                }
                assertNotNull(pad.config.getOrNull(SemanticsProperties.Disabled))
                assertTrue(
                    pad.config.getOrNull(SemanticsProperties.StateDescription)?.contains("Fixture control is unavailable") == true,
                )
                assertEquals(
                    Role.Button,
                    pad.config.getOrNull(SemanticsProperties.Role),
                    "Disabled commands remain recognizable as buttons",
                )
            }
        } finally {
            scene.close()
        }
    }

    @Test
    @OptIn(InternalComposeUiApi::class)
    fun commandPadsKeepPointerAndKeyboardActivationAndDisabledPointerGuards() {
        val seven = snapshot.copy(shortcuts = snapshot.shortcuts + DesktopCompanionShortcut("semantic:scratchpad", "Toggle scratchpad", ""))
        val actions = mutableListOf<DesktopCompanionAction>()
        var enabled by mutableStateOf(true)
        val scene = ImageComposeScene(640, 400, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionActionDeck(
                    seven,
                    emptyList(),
                    enabled = enabled,
                    onInvoke = { actions += it },
                    onToggle = {},
                    compactHeight = 400.dp,
                    unavailableReason = "Fixture control is unavailable",
                )
            }
        }
        fun settle() = repeat(3) {
            Snapshot.sendApplyNotifications()
            scene.render()
        }
        fun pad(shortcut: DesktopCompanionShortcut) = scene.nodes().single {
            it.hasLabel(shortcut.label) && it.config.getOrNull(SemanticsActions.OnClick) != null
        }
        fun click(shortcut: DesktopCompanionShortcut) {
            val center = pad(shortcut).boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, center, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, center, type = PointerType.Mouse)
            settle()
        }
        try {
            settle()
            seven.shortcuts.forEach { shortcut ->
                val bounds = pad(shortcut).boundsInRoot
                assertTrue(bounds.width >= 48f && bounds.height >= 48f)
                assertTrue(bounds.left >= 0f && bounds.right <= 640f && bounds.top >= 0f && bounds.bottom <= 400f)
                click(shortcut)
                assertEquals(DesktopCompanionAction("shortcut", shortcut.id), actions.last())
            }
            assertEquals(seven.shortcuts.map { it.id }, actions.map { it.target })
            val first = seven.shortcuts.first()
            assertTrue(pad(first).config[SemanticsActions.RequestFocus].action!!.invoke())
            settle()
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
            settle()
            assertEquals(seven.shortcuts.size + 1, actions.size)
            assertEquals(DesktopCompanionAction("shortcut", first.id), actions.last())
            enabled = false
            settle()
            val beforeDisabled = actions.toList()
            seven.shortcuts.forEach(::click)
            assertEquals(beforeDisabled, actions, "Disabled command pads must not invoke host actions")
        } finally {
            scene.close()
        }
    }

    @Test fun sixStarterButtonsFitPortraitAndLandscapeAndStillInvokeTheirAction() {
        for ((width, height) in listOf(390 to 844, 844 to 390, 640 to 360, 640 to 312)) {
            var invoked: DesktopCompanionAction? = null
            val scene = ImageComposeScene(width, height, Density(1f)) {
                LuminaTheme(darkTheme = true, colorSchemeOverride = omarchyWebsiteThemes.first().colorScheme()) {
                    SessionControlDeck(
                        visible = true, snapshot = snapshot, loading = false, errorMessage = null,
                        watchOnly = false, onRefresh = {
                        }, onDismiss = {
                        }, onDisconnect = {}, onInvokeAction = { invoked = it }, fullScreen = true, hostName = "Sample Omarchy",
                    )
                }
            }
            try {
                scene.draw("initial-$width")
                scene.nodes().single {
                    it.hasLabel(l10n(Res.string.session_omarchy_menu)) &&
                        it.config.getOrNull(SemanticsActions.OnClick) != null
                }
                    .config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("menu-$width")
                val tab = scene.nodes().single {
                    it.hasLabel(l10n(Res.string.ui_pinned_f93121)) &&
                        it.config.getOrNull(SemanticsActions.OnClick) != null
                }
                assertTrue(tab.config[SemanticsActions.OnClick].action!!.invoke())
                // Let the modal sheet finish its entrance before measuring hit areas.
                repeat(40) { frame ->
                    Snapshot.sendApplyNotifications()
                    scene.render((frame + 1) * 16_666_667L)
                }
                scene.draw("deck-$width-$height")
                val pads = snapshot.shortcuts.map { shortcut ->
                    scene.nodes().single { it.hasLabel(shortcut.label) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                }
                pads.forEach {
                    assertTrue(it.boundsInRoot.width >= 48f && it.boundsInRoot.height >= 48f, "$width: clipped pad ${it.boundsInRoot}")
                    assertTrue(it.boundsInRoot.left >= 0 && it.boundsInRoot.right <= width, "$width: horizontal overflow")
                    assertTrue(it.boundsInRoot.bottom <= height, "$width: button is clipped by the tools panel")
                }
                assertTrue(pads.first().config[SemanticsActions.OnClick].action!!.invoke())
                assertEquals(DesktopCompanionAction("shortcut", "semantic:workspace_previous"), invoked)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun scaledTextControlsRemainReachableByScrollingInAShortWindow() {
        val feedback = "This device is not allowed to open apps. Extend its app access on the computer."
        var invoked: DesktopCompanionAction? = null
        val scene = ImageComposeScene(640, 312, Density(1f, 1.5f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    visible = true, snapshot = snapshot, loading = false, errorMessage = null,
                    watchOnly = false, onRefresh = {}, onDismiss = {}, onDisconnect = {},
                    onInvokeAction = { invoked = it }, fullScreen = true,
                    actionStatus = feedback, actionFailed = true,
                )
            }
        }
        var frameTime = System.nanoTime()
        fun settle() {
            repeat(40) {
                Snapshot.sendApplyNotifications()
                frameTime += 16_666_667L
                scene.render(frameTime)
            }
        }
        fun button(label: String) = scene.nodes().single {
            it.hasLabel(label) && it.config.getOrNull(SemanticsActions.OnClick) != null
        }
        try {
            settle()
            button(l10n(Res.string.session_omarchy_menu)).config[SemanticsActions.OnClick].action!!.invoke()
            settle()
            button(l10n(Res.string.ui_pinned_f93121)).config[SemanticsActions.OnClick].action!!.invoke()
            settle()
            assertTrue(scene.nodes().any { it.hasLabel(feedback) }, "A prior refusal remains readable while controls stay usable")
            val scroller = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null &&
                    it.config.getOrNull(SemanticsActions.ScrollByOffset) != null &&
                    nodes(it).any { child -> child.hasLabel(l10n(Res.string.ui_run_on_the_computer_in_one_tap_9bb48c)) }
            }
            val clock = object : MonotonicFrameClock {
                override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                    frameTime += 16_666_667L
                    return onFrame(frameTime)
                }
            }
            val consumed = runBlocking(clock) { scroller.config[SemanticsActions.ScrollByOffset](Offset(0f, 420f)) }
            assertTrue(consumed.y > 0f, "Larger text must remain scrollable rather than shrinking its targets")
            settle()
            val last = button(l10n(Res.string.menu_open_item, "theme menu"))
            assertTrue(
                last.boundsInRoot.width >= 48f && last.boundsInRoot.height >= 48f,
                "A scrolled control keeps its complete hit target",
            )
            assertTrue(last.boundsInRoot.top >= 0f && last.boundsInRoot.bottom <= 312f, "The final control must be fully reachable")
            assertTrue(last.config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(DesktopCompanionAction("shortcut", "semantic:theme_menu"), invoked)
        } finally {
            scene.close()
        }
    }

    @Test fun sevenStarterControlsHaveBalancedHeaderSpacingAndAReachableFinalButtonWithBottomPadding() {
        val seven = snapshot.copy(shortcuts = snapshot.shortcuts + DesktopCompanionShortcut("semantic:scratchpad", "Toggle scratchpad", ""))
        for ((width, height) in listOf(390 to 844, 640 to 312)) {
            var invoked: DesktopCompanionAction? = null
            val scene = ImageComposeScene(width, height, Density(1f)) {
                LuminaTheme(darkTheme = true) {
                    SessionControlDeck(
                        visible = true, snapshot = seven, loading = false, errorMessage = null,
                        watchOnly = false, onRefresh = {}, onDismiss = {}, onDisconnect = {},
                        onInvokeAction = { invoked = it }, fullScreen = true,
                    )
                }
            }
            var frameTime = System.nanoTime()
            fun settle() {
                repeat(40) {
                    Snapshot.sendApplyNotifications()
                    frameTime += 16_666_667L
                    scene.render(frameTime)
                }
            }
            fun button(label: String) = scene.nodes().single {
                it.hasLabel(label) && it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            try {
                settle()
                button(l10n(Res.string.session_omarchy_menu)).config[SemanticsActions.OnClick].action!!.invoke()
                settle()
                button(l10n(Res.string.ui_pinned_f93121)).config[SemanticsActions.OnClick].action!!.invoke()
                settle()
                val title = scene.nodes().single { it.hasLabel(l10n(Res.string.ui_run_on_the_computer_in_one_tap_9bb48c)) }.boundsInRoot
                val tabs = button(l10n(Res.string.ui_pinned_f93121)).boundsInRoot
                assertTrue(title.top - tabs.bottom in 0f..32f, "The deck header must follow its tab without an empty feedback gap")
                val scroller = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null &&
                        it.config.getOrNull(SemanticsActions.ScrollByOffset) != null &&
                        nodes(it).any { child -> child.hasLabel(l10n(Res.string.ui_run_on_the_computer_in_one_tap_9bb48c)) }
                }
                val clock = object : MonotonicFrameClock {
                    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                        frameTime += 16_666_667L
                        return onFrame(frameTime)
                    }
                }
                val consumed = runBlocking(clock) { scroller.config[SemanticsActions.ScrollByOffset](Offset(0f, 420f)) }
                if (height == 312) assertTrue(consumed.y > 0f, "A short window must allow access to the seventh control")
                settle()
                val last = button(l10n(Res.string.menu_open_item, "theme menu"))
                val scrollBounds = scroller.boundsInRoot
                assertTrue(
                    last.boundsInRoot.width >= 48f && last.boundsInRoot.height >= 48f,
                    "The final control keeps its complete hit target",
                )
                assertTrue(
                    scrollBounds.bottom - last.boundsInRoot.bottom >= 12f,
                    "The final tile must have breathing room inside the scroller",
                )
                assertTrue(last.boundsInRoot.top >= 0f && last.boundsInRoot.bottom <= height, "The final control is fully visible")
                assertTrue(last.config[SemanticsActions.OnClick].action!!.invoke())
                assertEquals(DesktopCompanionAction("shortcut", "semantic:theme_menu"), invoked)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun editorRemainsScrollableInKeyboardSizedViewportAndPreservesSelection() {
        var favorites by mutableStateOf(emptyList<CompanionFavorite>())
        var selectedLayout by mutableStateOf(CompanionDeckLayout.AUTO)
        val catalog = deckCatalog(snapshot)
        val scene = ImageComposeScene(640, 844, Density(1f, 1.5f)) {
            LuminaTheme(darkTheme = true, colorSchemeOverride = omarchyWebsiteThemes.first().colorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    DeckEditorContent(
                        catalog = catalog,
                        favorites = favorites,
                        onToggle = { favorite -> favorites = listOf(favorite) },
                        onDismiss = {},
                        layout = selectedLayout,
                        onLayoutChange = { selectedLayout = it },
                    )
                }
            }
        }
        try {
            scene.constraints = Constraints.fixed(390, 844)
            scene.draw("editor-portrait")
            val row = scene.nodes().single {
                it.hasLabel(l10n(Res.string.session_previous_workspace)) &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            assertTrue(row.config[SemanticsActions.OnClick].action!!.invoke())
            val threeColumnChoice = scene.nodes().single {
                it.config.getOrNull(
                    SemanticsProperties.ContentDescription,
                )?.contains(l10n(Res.string.companion_deck_layout_content_description, "3 columns")) ==
                    true
            }
            assertEquals(Role.RadioButton, threeColumnChoice.config[SemanticsProperties.Role])
            assertTrue(threeColumnChoice.config[SemanticsActions.OnClick].action!!.invoke())
            assertEquals(CompanionDeckLayout.THREE_COLUMNS, selectedLayout)
            val search = scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
            assertTrue(search.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("workspace")))
            scene.draw("editor-portrait-selected")
            assertEquals("semantic:workspace_previous", favorites.single().id)
            assertEquals(
                ToggleableState.On,
                scene.nodes().single {
                    it.hasLabel(l10n(Res.string.session_previous_workspace))
                }.config[SemanticsProperties.ToggleableState],
            )
            scene.constraints = Constraints.fixed(640, 180)
            scene.draw("editor-landscape-keyboard")
            assertEquals(
                "workspace",
                scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.EditableText) != null
                }.config[SemanticsProperties.EditableText].text,
            )
            val scroller = scene.nodes().first { it.config.getOrNull(SemanticsActions.ScrollByOffset) != null }
            val scrollClock = object : MonotonicFrameClock {
                private var nanos = 0L
                override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                    nanos += 16_000_000L
                    return onFrame(nanos)
                }
            }
            val consumed = runBlocking(scrollClock) { scroller.config[SemanticsActions.ScrollByOffset](Offset(0f, 420f)) }
            assertTrue(consumed.y > 0f, "The editor must consume vertical scroll with the keyboard open")
            scene.draw("editor-landscape-scrolled")
            val visibleRows = scene.nodes().filter {
                it.config.getOrNull(SemanticsProperties.ToggleableState) != null &&
                    it.boundsInRoot.height >= 48f
            }
            assertTrue(visibleRows.isNotEmpty(), "Keyboard-sized viewport must still let users reach an action")
            assertEquals("semantic:workspace_previous", favorites.single().id)
        } finally {
            scene.close()
        }
    }
}
