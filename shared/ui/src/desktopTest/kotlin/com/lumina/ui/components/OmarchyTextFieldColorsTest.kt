package com.lumina.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextFieldColors
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.lumina.ui.theme.contrastRatio
import com.lumina.ui.theme.omarchyWebsiteThemes
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class OmarchyTextFieldColorsTest {
    @Test fun enabledInputStatesHaveReadableTextAndVisibleBoundariesInEveryPalette() {
        omarchyWebsiteThemes.forEach { theme ->
            var actual: TextFieldColors? = null
            val scene = ImageComposeScene(100, 100, Density(1f)) {
                MaterialTheme(colorScheme = theme.colorScheme()) {
                    actual = omarchyTextFieldColors()
                }
            }
            try {
                scene.render(System.nanoTime())
                val colors = assertNotNull(actual)
                assertTrue(
                    contrastRatio(colors.unfocusedIndicatorColor, colors.unfocusedContainerColor) >= 3f,
                    "${theme.id}: idle boundary",
                )
                assertTrue(contrastRatio(colors.focusedIndicatorColor, colors.focusedContainerColor) >= 3f, "${theme.id}: focus boundary")
                assertTrue(contrastRatio(colors.unfocusedTextColor, colors.unfocusedContainerColor) >= 4.5f, "${theme.id}: text")
                assertTrue(
                    contrastRatio(colors.unfocusedPlaceholderColor, colors.unfocusedContainerColor) >= 4.5f,
                    "${theme.id}: placeholder",
                )
                assertTrue(colors.unfocusedIndicatorColor.alpha == 1f, "${theme.id}: control border must not fade into the container")
            } finally {
                scene.close()
            }
        }
    }
}
