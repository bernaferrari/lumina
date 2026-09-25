package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.*
import com.luminaflex.ui.components.LuminaOmarchyBackdrop
import com.luminaflex.ui.theme.LuminaTheme
import com.luminaflex.ui.theme.omarchyWebsiteTheme
import java.io.File
import kotlin.test.*

/** The home is one model at every size: bar, heading with find/add, one list of computers. */
@OptIn(ExperimentalComposeUiApi::class)
class UnifiedHomeLayoutTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
    private fun SemanticsNode.hasLabel(value: String) = hasText(value) || config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true
    private fun ImageComposeScene.click(label: String) =
        nodes().first { it.hasLabel(label) && it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()

    private val sizes = listOf(390 to 800, 844 to 390, 1280 to 800)

    private val studio = RemoteHost(
        "studio",
        "Studio",
        Platform.LINUX,
        presence = HostPresence(discoverySighting = DiscoverySighting.MDNS),
    )
    private val laptop = RemoteHost("field", "Field laptop", Platform.LINUX)

    private fun scene(
        width: Int,
        height: Int,
        theme: String = "omarchy:miasma",
        scale: Float = 1f,
        content: @Composable (desktopLayout: Boolean) -> Unit,
    ) = ImageComposeScene(width, height, Density(1f, scale)) {
        LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme(theme)!!.colorScheme()) {
            LuminaOmarchyBackdrop {
                val desktopLayout = width >= 840
                Column(Modifier.fillMaxSize()) {
                    LuminaHomeBar(onShare = {}, onOpenSettings = {}, compact = width < 600)
                    Box(Modifier.weight(1f).fillMaxSize(), contentAlignment = Alignment.TopCenter) { content(desktopLayout) }
                }
            }
        }
    }

    private fun ImageComposeScene.saveAs(name: String) {
        System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { directory ->
            File(directory).mkdirs()
            File(directory, "$name.png").writeBytes(render(System.nanoTime()).encodeToData()!!.bytes)
        }
    }

    @Test fun populatedHomeUsesOneCompactListWithTheSameActionsAtEveryWidth() {
        for ((width, height) in sizes) {
            val calls = mutableListOf<String>()
            val scene = scene(width, height) { desktopLayout ->
                OmarchyHome(
                    hosts = listOf(studio, laptop),
                    error = null,
                    onAdd = { calls.add("add") },
                    onConnect = { calls.add(it.id) },
                    onDismissError = {},
                    onSearch = { calls.add("search") },
                    reachability = mapOf("field" to HostOnlineStatus("field", online = false, lastSeenEpochMs = System.currentTimeMillis() - 26 * 3_600_000L)),
                    hasOtherComputers = true,
                    otherComputers = { divider ->
                        divider()
                        VncMachineRow(
                            VncMachine(id = "mini", name = "Mac mini", host = "192.168.1.20"),
                            onConnect = { calls.add("mini") },
                            onWake = null, onEdit = {}, onRemove = {},
                            desktopLayout = desktopLayout,
                        )
                    },
                    desktopLayout = desktopLayout,
                    modifier = Modifier.widthIn(max = if (desktopLayout) 880.dp else 640.dp),
                )
            }
            try {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
                scene.saveAs("home-$width-$height")
                val row = scene.nodes().first { node ->
                    node.config.getOrNull(SemanticsActions.OnClick) != null && descendants(node).any { it.hasText("Studio") }
                }
                assertTrue(row.boundsInRoot.height in 56f..96f, "Computer rows stay compact")
                assertTrue(row.boundsInRoot.width <= 800f)
                assertEquals(1, scene.nodes().count { it.hasText("Studio") })
                assertTrue(scene.nodes().any { it.hasText("VNC") }, "Other protocols carry a visible badge")
                assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Lumina") == true })
                assertTrue(scene.nodes().any { it.hasLabel("Share this computer") })
                assertTrue(scene.nodes().any { it.hasLabel("Settings") })
                assertFalse(scene.nodes().any { it.hasText("Find nearby computers") }, "Nearby lives inside Add, not beside the list")
                assertFalse(scene.nodes().any { it.hasLabel("Address book") }, "Saved computers live in Settings")
                val add = scene.nodes().first { it.hasText(if (width >= 840) "Add computer" else "Add") }
                assertTrue(add.boundsInRoot.bottom <= row.boundsInRoot.top, "Add sits in the heading above the list")
                scene.click("Studio")
                scene.click("Find a computer")
                scene.click(if (width >= 840) "Add computer" else "Add")
                assertEquals(listOf("studio", "search", "add"), calls)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun emptyHomeOffersOneActionAndASetupPathAtEveryWidth() {
        for ((width, height) in sizes + (390 to 700)) {
            var added = 0
            var setup = 0
            val scene = scene(width, height, theme = "omarchy:gruvbox", scale = if (height == 700) 1.6f else 1f) { desktopLayout ->
                OmarchyHome(
                    hosts = emptyList(), error = null,
                    onAdd = { added++ }, onSetup = { setup++ }, onConnect = {}, onDismissError = {},
                    desktopLayout = desktopLayout,
                )
            }
            try {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
                scene.saveAs("home-empty-$width-$height")
                val add = scene.nodes().single { it.hasText("Add computer") }
                val title = scene.nodes().single { it.hasText("Add your computer.") }
                assertTrue(title.boundsInRoot.bottom <= add.boundsInRoot.top)
                assertTrue(add.boundsInRoot.bottom < height, "The first action stays visible")
                assertTrue(kotlin.math.abs(add.boundsInRoot.center.x - width / 2f) < 2f, "The first action is centered")
                scene.click("Add computer")
                scene.click("Set up the other computer")
                assertEquals(1, added)
                assertEquals(1, setup)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun connectionErrorsAreDismissibleAndExplainTheNextStep() {
        var dismissed = false
        val scene = scene(390, 800) { desktopLayout ->
            OmarchyHome(
                hosts = listOf(studio), error = "QUIC handshake timed out",
                onAdd = {}, onConnect = {}, onDismissError = { dismissed = true },
                desktopLayout = desktopLayout,
            )
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
            scene.saveAs("home-error-390-800")
            assertTrue(scene.nodes().any { it.hasText("Couldn’t connect") })
            assertFalse(scene.nodes().any { it.hasText("QUIC handshake timed out") }, "Technical detail is on demand")
            scene.click("Technical details")
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
            assertTrue(scene.nodes().any { it.hasText("QUIC handshake timed out") })
            scene.click("Dismiss")
            assertTrue(dismissed)
        } finally {
            scene.close()
        }
    }
}
