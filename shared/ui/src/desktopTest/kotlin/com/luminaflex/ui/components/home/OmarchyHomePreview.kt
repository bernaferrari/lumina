package com.luminaflex.ui.components.home

import androidx.compose.material3.Surface
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.renderComposeScene
import androidx.compose.ui.unit.Density
import com.luminaflex.ui.theme.LuminaTheme
import org.jetbrains.skia.EncodedImageFormat

/** Renders the production mobile home at compact and regular phone sizes. */
@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    for ((width, height) in listOf(360 to 640, 430 to 850)) {
        val image = renderComposeScene(width, height, Density(1f)) {
            LuminaTheme(darkTheme = true, dynamicColor = false) {
                Surface {
                    OmarchyHome(emptyList(), false, null, {}, {}, {}, {})
                }
            }
        }
        java.io.File("/tmp/lumina-home-$width.png").writeBytes(checkNotNull(image.encodeToData(EncodedImageFormat.PNG)).bytes)
        image.close()
        for (dark in listOf(true, false)) {
            val welcome = renderComposeScene(width, height, Density(1f)) {
                LuminaTheme(darkTheme = dark, dynamicColor = false) {
                    MobileWelcome({}, {}, {})
                }
            }
            java.io.File(
                "/tmp/lumina-welcome-$width-${if (dark) "dark" else "light"}.png",
            ).writeBytes(checkNotNull(welcome.encodeToData(EncodedImageFormat.PNG)).bytes)
            welcome.close()
        }
    }
}
