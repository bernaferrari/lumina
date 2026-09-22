package com.luminaflex.ui.components.home

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.luminaflex.domain.model.*
import com.luminaflex.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class ComputerSearchDialogTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private inner class Search(val width: Int = 390, val height: Int = 800) : AutoCloseable {
        val calls = mutableListOf<String>()
        var visible by mutableStateOf(true)
        val scene = ImageComposeScene(width, height, Density(1f)) {
            LuminaTheme {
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
        override fun close() = scene.close()
    }

    @Test fun discoveredVncRetainsItsConnectionTypeInSearch() {
        val host = RemoteHost(
            "nearby",
            "MacBook",
            Platform.MACOS,
            capabilities = Capability(transport = TransportType.VNC),
            address = "192.168.0.11",
        )
        assertEquals("VNC · Mac · 192.168.0.11", host.computerSearchDetail())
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
            search.key(Key.DirectionDown)
            search.key(Key.Enter)
            assertEquals(listOf("dismiss", "vnc"), search.calls)
        }
        Search().use { search ->
            search.input("missing")
            search.key(Key.Enter)
            assertTrue(search.calls.isEmpty())
            assertTrue(search.text("No matching computers"))
            search.key(Key.Escape)
            assertEquals(listOf("dismiss"), search.calls)
        }
    }

    @Test fun searchKeepsResultsVisibleAtPhoneLandscapeAndDesktopWidths() {
        for ((width, height) in listOf(390 to 800, 844 to 390, 1280 to 800)) {
            Search(width, height).use { search ->
                search.input("office")
                assertTrue(search.text("Work PC"))
                assertFalse(search.text("Studio"))
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { directory ->
                    File(directory).mkdirs()
                    File(
                        directory,
                        "computer-search-${width}x$height.png",
                    ).writeBytes(search.scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
            }
        }
    }
}
