package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import java.io.File
import kotlin.test.Test

/** Renders the Hyprland control deck at desktop and phone sizes for visual review. */
@OptIn(ExperimentalComposeUiApi::class)
class CompanionDeckGalleryTest {
    @Test fun deckRendersAtDesktopAndPhoneSizes() {
        for ((width, height) in listOf(1280 to 800, 390 to 800)) {
            val scene = ImageComposeScene(width, height, Density(1f)) {
                LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:tokyo-night")!!.colorScheme()) {
                    SessionControlDeckPreview()
                }
            }
            try {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { dir ->
                    File(dir).mkdirs()
                    File(dir, "deck-$width-$height.png").writeBytes(scene.render(System.nanoTime() + 1_000_000_000).encodeToData()!!.bytes)
                }
            } finally {
                scene.close()
            }
        }
    }
}
