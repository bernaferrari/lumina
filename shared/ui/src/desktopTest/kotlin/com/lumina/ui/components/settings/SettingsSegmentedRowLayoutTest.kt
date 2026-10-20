package com.lumina.ui.components.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.Res
import com.lumina.ui.res.ui_frame_rate_68e19e
import com.lumina.ui.res.ui_frames_per_second_auto_adjusts_up_to_60_2fc13b
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.HomeSettingsState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class SettingsSegmentedRowLayoutTest {
    @Test
    fun pictureLabelsKeepReadableSpaceInTheActualWideSettingsPage() {
        val scene = ImageComposeScene(680, 1600, Density(1f)) {
            LuminaTheme {
                Column(Modifier.padding(horizontal = 20.dp)) {
                    SettingsStreamingPage(
                        settings = HomeSettingsState(),
                        updateSetting = {},
                        onStreamQualityChanged = {},
                        onHighQualityColorChanged = {},
                        onSmoothScalingChanged = {},
                    )
                }
            }
        }
        try {
            scene.draw()
            val title = scene.text(l10n(Res.string.ui_frame_rate_68e19e))
            val help = scene.text(l10n(Res.string.ui_frames_per_second_auto_adjusts_up_to_60_2fc13b))
            assertEquals(1, title.layout().lineCount, "Frame rate must not split in a wide settings dialog")
            assertTrue(help.layout().lineCount <= 2, "The help must not become a narrow column: ${help.boundsInRoot}")
            assertTrue(help.boundsInRoot.width >= 240f, "The choices must reserve room for explanatory text")
        } finally {
            scene.close()
        }
    }

    @Test
    fun everyFrameRateStaysReadableAndClickableAtCompactWidthsAndLargeFont() {
        val options = listOf(null to "Auto", 15 to "15", 30 to "30", 60 to "60", 120 to "120")
        for ((width, scale) in listOf(320 to 1f, 320 to 1.8f, 680 to 1.8f)) {
            val selected = mutableStateOf<Int?>(-1)
            val changes = mutableListOf<Int?>()
            val scene = ImageComposeScene(width, 400, Density(1f, scale)) {
                LuminaTheme {
                    SettingsSegmentedRow(
                        title = "Frame rate",
                        description = "Frames per second. Auto adjusts up to 60.",
                        options = options,
                        selected = selected.value,
                        onSelected = {
                            selected.value = it
                            changes += it
                        },
                    )
                }
            }
            try {
                scene.draw()
                assertEquals(1, scene.text(l10n(Res.string.ui_frame_rate_68e19e)).layout().lineCount)
                for ((value, label) in options) {
                    val choice = scene.nodes().single {
                        it.config.getOrNull(SemanticsProperties.Role) == androidx.compose.ui.semantics.Role.RadioButton &&
                            descendants(it).any { node -> node.hasText(label) }
                    }
                    val bounds = choice.boundsInRoot
                    assertTrue(bounds.width >= 48f && bounds.height >= 48f, "$width/$scale: $label needs a complete 48dp target: $bounds")
                    assertTrue(bounds.left >= 0f && bounds.right <= width && bounds.top >= 0f && bounds.bottom <= 400f)
                    val textLayout = scene.text(label).layout()
                    assertFalse(
                        textLayout.hasVisualOverflow,
                        "$width/$scale: $label must remain fully readable: target=$bounds text=${textLayout.size} " +
                            "widthOverflow=${textLayout.didOverflowWidth} heightOverflow=${textLayout.didOverflowHeight} " +
                            "ellipsized=${textLayout.isLineEllipsized(0)} style=${textLayout.layoutInput.style}",
                    )
                    assertFalse(textLayout.isLineEllipsized(0), "$width/$scale: $label must not hide behind an ellipsis")
                    scene.sendPointerEvent(PointerEventType.Press, bounds.center, type = PointerType.Touch)
                    scene.sendPointerEvent(PointerEventType.Release, bounds.center, type = PointerType.Touch)
                    scene.draw()
                    assertEquals(value, selected.value, "$width/$scale: $label must remain selectable")
                }
                assertEquals(options.map { it.first }, changes, "Every displayed option must select its own value exactly once")
            } finally {
                scene.close()
            }
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.unmergedRootSemanticsNode) }
    private fun SemanticsNode.hasText(text: String) = config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
    private fun ImageComposeScene.text(text: String) = nodes().single {
        it.hasText(text) &&
            it.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null
    }
    private fun SemanticsNode.layout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        assertTrue(config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results))
        return results.single()
    }
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        render(System.nanoTime()).close()
    }
}
