package com.luminaflex.ui.components.home

import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import com.luminaflex.ui.theme.omarchyWebsiteTheme
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.luminaflex.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class HomeEmptyStateTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test
    fun desktopEmptyStateKeepsTheFirstActionCompactAndReachable() {
        var added = false
        val scene = ImageComposeScene(1200, 760, Density(1f)) {
            LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:miasma")!!.colorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    OmarchyHome(
                        hosts = emptyList(), discovering = false, error = null,
                        onAdd = { added = true }, onDiscover = {}, onConnect = {}, onDismissError = {},
                        desktopLayout = true,
                    )
                }
            }
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
            val nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            assertTrue(nodes.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Add your computer." } == true })
            assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Lumina") == true })
            val add = nodes.first { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Add computer" } == true }
            assertNotNull(add.config.getOrNull(SemanticsActions.OnClick)?.action).invoke()
            assertTrue(added)
            System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { directory ->
                File(directory).mkdirs()
                File(directory, "empty-home-desktop.png").writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
            }
        } finally {
            scene.close()
        }
    }

    @Test
    fun emptyHomeGroupsRealActionsAroundLogoAcrossWindowSizes() {
        for ((width, height, scale) in listOf(Triple(1200, 760, 1f), Triple(390, 640, 1f), Triple(680, 320, 1f), Triple(390, 700, 1.6f))) {
            var added = 0
            var discovered = 0
            var shared = 0
            val scene = ImageComposeScene(width, height, Density(1f, scale)) {
                LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:gruvbox")!!.colorScheme()) {
                    Surface(Modifier.fillMaxSize()) {
                    OmarchyHome(
                        hosts = emptyList(), discovering = false, error = null,
                        onAdd = { added++ }, onDiscover = { discovered++ }, onConnect = {}, onDismissError = {},
                        onShare = { shared++ },
                    )
                    }
                }
            }
            try {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
                val nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                fun textNode(text: String) = nodes.single {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { item -> item.text == text } == true
                }
                val add = textNode("Add computer")
                val share = textNode("Share this computer")
                val nearby = textNode("Find nearby computers")
                val logo = nodes.single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Lumina") == true }
                assertTrue(logo.boundsInRoot.bottom <= add.boundsInRoot.top)
                assertTrue(add.boundsInRoot.bottom <= share.boundsInRoot.top)
                assertTrue(add.boundsInRoot.top - logo.boundsInRoot.bottom < 64 * scale, "Primary action stays close to the logo")
                assertTrue(share.boundsInRoot.bottom < height && nearby.boundsInRoot.bottom < height, "Utilities stay visible")
                assertTrue(kotlin.math.abs(add.boundsInRoot.center.x - width / 2f) < 2f, "Primary action is centered")
                assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text.contains("pairing link") } == true })
                listOf(add, nearby, share).forEach { node ->
                    assertNotNull(node.config.getOrNull(SemanticsActions.OnClick)?.action).invoke()
                }
                assertEquals(1, added)
                assertEquals(1, discovered)
                assertEquals(1, shared)
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { directory ->
                    File(directory).mkdirs()
                    File(directory, "empty-home-$width-$height-$scale.png").writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
            } finally {
                scene.close()
            }
        }
    }
}
