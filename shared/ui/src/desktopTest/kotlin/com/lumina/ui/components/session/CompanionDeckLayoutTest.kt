package com.lumina.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
import com.lumina.engine.protocol.*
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
    private fun SemanticsNode.hasText(text: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
    private fun ImageComposeScene.draw(name: String) {
        Snapshot.sendApplyNotifications()
        val image = render()
        val file = File("build/outputs/deck-orientation/$name.png")
        file.parentFile.mkdirs()
        file.writeBytes(image.encodeToData()!!.bytes)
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
                scene.nodes().single { it.hasText("Tools") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                    .config[SemanticsActions.OnClick].action!!.invoke()
                scene.draw("menu-$width")
                val tab = scene.nodes().single {
                    it.hasText("Computer controls") &&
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
                    scene.nodes().single { it.hasText(shortcut.label) && it.config.getOrNull(SemanticsActions.OnClick) != null }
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
            val row = scene.nodes().single { it.hasText("Previous workspace") && it.config.getOrNull(SemanticsActions.OnClick) != null }
            assertTrue(row.config[SemanticsActions.OnClick].action!!.invoke())
            val threeColumnChoice = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Deck layout 3 columns") == true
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
                    it.hasText("Previous workspace")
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
