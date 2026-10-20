package com.lumina.ui.components

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import com.lumina.ui.res.Res
import com.lumina.ui.res.ab_display_name
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class RenameHostDialogTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun renameSelectsNameAndSupportsKeyboardSaveAndCancel() {
        var visible by mutableStateOf(true)
        val saved = mutableListOf<String>()
        val scene = ImageComposeScene(900, 650, Density(1f)) {
            LuminaTheme {
                LuminaRenameHostDialog(visible, "Studio", { visible = false }, {
                    saved.add(it)
                    visible = false
                })
            }
        }
        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
        }
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        fun field() = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        fun key(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
            draw()
        }
        try {
            draw()
            draw()
            assertTrue(field().config[SemanticsProperties.Focused])
            assertEquals(TextRange(0, 6), field().config[SemanticsProperties.TextSelectionRange])
            assertFalse(
                nodes().any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text ->
                        text.text == l10n(Res.string.ab_display_name) ||
                            text.text.startsWith("This name appears")
                    } ==
                        true
                },
            )
            field().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("   "))
            draw()
            key(Key.Enter)
            assertTrue(visible)
            assertTrue(saved.isEmpty())
            field().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(" Office "))
            draw()
            key(Key.Enter)
            assertEquals(listOf("Office"), saved)
            assertFalse(visible)
            visible = true
            draw()
            draw()
            assertEquals(TextRange(0, 6), field().config[SemanticsProperties.TextSelectionRange])
            key(Key.Escape)
            assertFalse(visible)
            assertEquals(listOf("Office"), saved)
        } finally {
            scene.close()
        }
    }
}
