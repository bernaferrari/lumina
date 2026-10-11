package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Renders the Hyprland control deck at desktop and phone sizes for visual review. */
@OptIn(ExperimentalComposeUiApi::class)
class CompanionDeckGalleryTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    private fun render(name: String, vararg expected: String, width: Int, height: Int) {
        val scene = ImageComposeScene(width, height, Density(1f)) {
            LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:tokyo-night")!!.colorScheme()) {
                SessionControlDeckPreview()
            }
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
            val texts = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .flatMap {
                    it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } +
                        it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }
            expected.forEach { assertTrue(it in texts, "$name ($width×$height) shows $it — got $texts") }
            assertTrue(
                scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                    .any { it.config.getOrNull(SemanticsProperties.TestTag) == "session-windows" },
                "Window navigation stays available at $width×$height",
            )
            System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { dir ->
                File(dir).mkdirs()
                File(dir, "deck-$width-$height.png").writeBytes(scene.render(System.nanoTime() + 1_000_000_000).encodeToData()!!.bytes)
            }
        } finally {
            scene.close()
        }
    }

    @Test fun deckRendersAtDesktopAndPhoneSizes() {
        for ((width, height) in listOf(1280 to 800, 390 to 800)) {
            // Header identity and the window switcher stay labelled at both
            // desktop and phone sizes.
            render("deck", if (width < 500) "web" else "1", width = width, height = height)
        }
        // Desktop keeps only the compact controls over the video. Window names
        // are available through Windows, rather than a second bottom strip.
        render("deck-wide", "1", "2", width = 1280, height = 800)
    }
}
