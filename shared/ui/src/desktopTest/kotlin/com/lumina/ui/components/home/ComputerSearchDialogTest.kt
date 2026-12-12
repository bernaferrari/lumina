package com.lumina.ui.components.home

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.*
import com.lumina.ui.res.Res
import com.lumina.ui.res.back
import com.lumina.ui.res.close
import com.lumina.ui.res.home_search_computers
import com.lumina.ui.res.home_search_empty
import com.lumina.ui.testing.l10n
import com.lumina.ui.text.resolve
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.viewmodel.friendlyPlatformLabel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
class ComputerSearchDialogTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private inner class Search(
        val width: Int = 390,
        val height: Int = 800,
        val theme: String = "tokyo-night",
        val initialQuery: String = "",
    ) : AutoCloseable {
        val calls = mutableListOf<String>()
        var visible by mutableStateOf(true)
        val scene = ImageComposeScene(width, height, Density(1f)) {
            LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:$theme")!!.colorScheme()) {
                if (visible) {
                    ComputerSearchDialog(
                        listOf(
                            ComputerSearchEntry("lumina:1", "Studio", "Linux · 192.168.0.10") { calls.add("lumina") },
                            ComputerSearchEntry("vnc:1", "Studio", "VNC · 192.168.0.11:5900") { calls.add("vnc") },
                            ComputerSearchEntry("rdp:1", "Work PC", "RDP · office.local:3389") { calls.add("rdp") },
                        ),
                        onDismiss = {
                            calls.add("dismiss")
                            visible = false
                        },
                        onAdd = { calls.add("add") },
                        initialQuery = initialQuery,
                    )
                }
            }
        }
        init {
            draw()
            draw()
        }
        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
        }
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        fun input(value: String) {
            nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
                .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
            draw()
        }
        fun key(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
            draw()
        }
        fun text(value: String) = nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == value } == true }
        fun selected(value: String) = nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                descendants(node).any { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == value } == true }
        }
        override fun close() = scene.close()
    }

    @Test fun typingOnHomeSeedsTheSearchAndKeepsTheCursorAfterIt() {
        Search(initialQuery = "wo").use { search ->
            val field = search.nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
            assertEquals("wo", field.config.getOrNull(SemanticsProperties.EditableText)?.text)
            assertEquals(2, field.config.getOrNull(SemanticsProperties.TextSelectionRange)?.start, "The next letter types after the first")
            assertTrue(search.nodes().any { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Work PC" } == true })
            assertFalse(search.nodes().any { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Studio" } == true })
        }
    }

    @Test fun onlyBareLettersAndDigitsStartASearch() {
        fun typed(key: Key, code: Int, ctrl: Boolean = false) = typeToSearchCharacter(
            KeyEvent(key, KeyEventType.KeyDown, codePoint = code, isCtrlPressed = ctrl),
        )
        assertEquals("s", typed(Key.S, 's'.code))
        assertEquals("7", typed(Key.Seven, '7'.code))
        assertNull(typed(Key.K, 'k'.code, ctrl = true), "Shortcuts are not typing")
        assertNull(typed(Key.Spacebar, ' '.code))
        assertNull(typed(Key.Tab, '\t'.code))
    }

    @Test fun searchHasOneDismissActionAndAppBarOpensSearch() {
        Search().use { search ->
            val descriptions = search.nodes().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            assertFalse(l10n(Res.string.back) in descriptions)
            assertEquals(
                1,
                search.nodes().count { node ->
                    node.config.getOrNull(SemanticsActions.OnClick) != null &&
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == l10n(Res.string.close) } == true
                },
            )
        }
        var opened = false
        val scene = ImageComposeScene(800, 400, Density(1f)) {
            LuminaTheme {
                OmarchyHome(
                    hosts = listOf(RemoteHost("studio", "Studio", Platform.LINUX)),
                    onAdd = {},
                    onConnect = {},
                    onSearch = { opened = true },
                )
            }
        }
        try {
            scene.render(System.nanoTime())
            val nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            val button = nodes.first {
                l10n(Res.string.home_search_computers) in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            button.config[SemanticsActions.OnClick].action!!.invoke()
            assertTrue(opened)
        } finally {
            scene.close()
        }

        val noSearchScene = ImageComposeScene(800, 400, Density(1f)) {
            LuminaTheme {
                OmarchyHome(
                    hosts = listOf(RemoteHost("studio", "Studio", Platform.LINUX)),
                    onAdd = {},
                    onConnect = {},
                    onSearch = null,
                )
            }
        }
        try {
            noSearchScene.render(System.nanoTime())
            val nodes = noSearchScene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            assertFalse(
                nodes.any {
                    l10n(Res.string.home_search_computers) in
                        it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                },
            )
        } finally {
            noSearchScene.close()
        }
    }

    @Test fun discoveredVncRetainsItsConnectionTypeInSearch() {
        val host = RemoteHost(
            "nearby",
            "MacBook",
            Platform.MACOS,
            capabilities = Capability(transport = TransportType.VNC),
            address = "192.168.0.11",
        )
        assertEquals("VNC · Mac · 192.168.0.11", host.computerSearchDetail(runBlocking { friendlyPlatformLabel(host).resolve() }))
    }

    @Test fun nameAddressAndProtocolSearchConnectTheCorrectRealEntry() {
        for ((query, expected) in listOf("STUDIO .10" to "lumina", "vnc .11" to "vnc", "office" to "rdp")) {
            Search().use { search ->
                search.input(query)
                search.key(Key.Enter)
                assertEquals(listOf("dismiss", expected), search.calls)
            }
        }
    }

    @Test fun keyboardSelectionAndEscapeNeverConnectTheWrongComputer() {
        Search().use { search ->
            assertTrue(search.selected("Studio"), "The first result previews the destination Enter will open")
            search.key(Key.DirectionDown)
            assertTrue(search.selected("VNC · 192.168.0.11:5900"), "Down moves the highlight to the next computer")
            search.key(Key.Enter)
            assertEquals(listOf("dismiss", "vnc"), search.calls)
        }
        Search().use { search ->
            search.input("missing")
            search.key(Key.Enter)
            assertTrue(search.calls.isEmpty())
            assertTrue(search.text(l10n(Res.string.home_search_empty)))
            search.key(Key.Escape)
            assertEquals(listOf("dismiss"), search.calls)
        }
    }

    @Test fun enterOnCloseDismissesEvenWithAComputerHighlighted() {
        Search().use { search ->
            val close = search.nodes().single { node ->
                node.config.getOrNull(SemanticsActions.RequestFocus) != null &&
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == l10n(Res.string.close) } == true
            }
            close.config[SemanticsActions.RequestFocus].action!!.invoke()
            search.draw()
            search.key(Key.Enter)
            assertEquals(listOf("dismiss"), search.calls)
        }
    }

    @Test fun searchKeepsResultsVisibleAtPhoneLandscapeAndDesktopWidths() {
        for ((width, height) in listOf(390 to 800, 844 to 390, 1280 to 800)) {
            for (theme in listOf("tokyo-night", "gruvbox")) {
                Search(width, height, theme).use { search ->
                    search.input("office")
                    assertTrue(search.text("Work PC"))
                    assertFalse(search.text("Studio"))
                    System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { directory ->
                        File(directory).mkdirs()
                        File(
                            directory,
                            "computer-search-$theme-${width}x$height.png",
                        ).writeBytes(search.scene.render(System.nanoTime()).encodeToData()!!.bytes)
                    }
                }
            }
        }
    }
}
