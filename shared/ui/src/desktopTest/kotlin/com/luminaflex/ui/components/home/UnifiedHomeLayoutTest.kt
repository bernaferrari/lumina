package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.*
import com.luminaflex.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class UnifiedHomeLayoutTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true

    @Test fun populatedHomeUsesCompactRowsAndTheSameActionsAtEveryWidth() {
        for ((width, height) in listOf(390 to 800, 1280 to 800, 844 to 390)) {
            val calls = mutableListOf<String>()
            val scene = ImageComposeScene(width, height, Density(1f)) {
                LuminaTheme {
                    Surface {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                            OmarchyHome(
                                hosts = listOf(
                                    RemoteHost(
                                        "studio",
                                        "Studio computer",
                                        Platform.LINUX,
                                        presence = HostPresence(discoverySighting = DiscoverySighting.MDNS),
                                    ),
                                ),
                                discovering = false, error = null,
                                onAdd = { calls.add("add") }, onDiscover = { calls.add("discover") },
                                onConnect = { calls.add(it.id) }, onDismissError = {},
                                onShare = { calls.add("share") },
                                modifier = Modifier.widthIn(max = 840.dp),
                            )
                        }
                    }
                }
            }
            try {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
                val row = scene.nodes().first { node ->
                    node.config.getOrNull(SemanticsActions.OnClick) != null && descendants(node).any { it.hasText("Studio computer") }
                }
                assertTrue(row.boundsInRoot.height in 48f..140f, "Computer rows must not become oversized preview cards")
                assertTrue(row.boundsInRoot.width <= 840f)
                assertEquals(1, scene.nodes().count { it.hasText("Studio computer") })
                assertTrue(
                    scene.nodes().any {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Lumina") == true
                    },
                    "Branding must remain visible after discovery populates the home",
                )
                assertFalse(scene.nodes().any { it.hasText("Ready to connect") }, "Discovery alone is not authenticated reachability")
                for (label in listOf("Add computer", "Find nearby computers", "Share this computer")) {
                    assertTrue(scene.nodes().any { it.hasText(label) }, label)
                }
                row.config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(listOf("studio"), calls)
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { directory ->
                    File(directory).mkdirs()
                    File(directory, "unified-home-${width}x$height.png").writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
            } finally {
                scene.close()
            }
        }
    }
}
