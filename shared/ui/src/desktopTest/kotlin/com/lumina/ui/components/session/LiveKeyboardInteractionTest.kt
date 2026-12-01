package com.lumina.ui.components.session

import com.lumina.ui.res.session_backspace
import com.lumina.ui.res.session_arrow_right
import com.lumina.ui.res.session_arrow_left
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Density
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.Res
import com.lumina.ui.res.fine_send_text
import com.lumina.ui.res.sui_key_ctrl
import com.lumina.ui.res.sui_key_shift
import com.lumina.ui.res.sui_key_super
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.awt.Canvas
import kotlin.test.*
import java.awt.event.KeyEvent as AwtKeyEvent

/** Actual default desktop keyboard, including its shared live field and modifier buttons. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class LiveKeyboardInteractionTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        repeat(6) { render(System.nanoTime() + it * 16_000_000L) }
    }
    private fun ImageComposeScene.field() = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
    private fun ImageComposeScene.type(text: String) {
        field().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
        draw()
    }
    private fun ImageComposeScene.typePhysical(key: Key, char: Char) {
        sendKeyEvent(KeyEvent(key = key, type = KeyEventType.KeyDown, codePoint = char.code))
        sendKeyEvent(
            KeyEvent(
                key = Key.Unknown,
                type = KeyEventType.Unknown,
                codePoint = char.code,
                nativeEvent = AwtKeyEvent(Canvas(), AwtKeyEvent.KEY_TYPED, 0L, 0, AwtKeyEvent.VK_UNDEFINED, char),
            ),
        )
        sendKeyEvent(KeyEvent(key = key, type = KeyEventType.KeyUp, codePoint = char.code))
        draw()
    }
    private fun ImageComposeScene.activate(label: String) {
        nodes().single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }.config[SemanticsActions.OnClick].action!!.invoke()
        draw()
    }
    private fun keyboard(batches: MutableList<List<SunshineInputEvent>>) = ImageComposeScene(440, 320, Density(1f)) {
        LuminaTheme { CompanionStreamKeyboard(true, "", {}, {}, {}, onChord = batches::add) }
    }.apply { draw() }

    @Test fun draftArrowsAndBackspaceEditTheSameLocalSelection() {
        val state = InlineSessionKeyboardState().apply {
            chooseMode(InlineTypingMode.Draft)
            draft = TextFieldValue("a😀b", TextRange(4))
        }
        val sent = mutableListOf<List<SunshineInputEvent>>()
        val scene = ImageComposeScene(440, 320, Density(1f)) {
            LuminaTheme {
                Column {
                    InlineSessionKeyboardAccessory(state, enabled = true, active = true, onInput = sent::add, onHide = {})
                    InlineSessionTypingInput(state, enabled = true, onInput = sent::add, onSendDraft = { null })
                }
            }
        }
        try {
            scene.draw()
            scene.activate(l10n(Res.string.session_arrow_left))
            assertEquals(TextRange(3), state.draft.selection)
            scene.activate(l10n(Res.string.session_backspace))
            assertEquals("ab", state.draft.text)
            scene.activate(l10n(Res.string.session_arrow_right))
            assertEquals(TextRange(2), state.draft.selection)
            assertTrue(sent.isEmpty())
        } finally {
            scene.close()
        }
    }

    @Test fun defaultFieldIsVisibleAndSendsImmediatelyWithoutSendOrLocalHistory() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        val scene = keyboard(batches)
        try {
            val bounds = scene.field().boundsInRoot
            assertTrue(bounds.width > 200 && bounds.height >= 48)
            scene.type("a")
            scene.type("b")
            scene.type("ação 😀\nnext")
            assertEquals(listOf("a", "b", "ação 😀\nnext"), batches.flatten().map { (it as SunshineInputEvent.Text).text })
            assertEquals("", scene.field().config[SemanticsProperties.EditableText].text, "No committed text remains in the input")
            assertFalse(
                scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == l10n(Res.string.fine_send_text) } == true
                },
            )
        } finally {
            scene.close()
        }
    }

    @Test fun desktopModifierButtonsApplyToLiveTextAndConsumeTheirLatches() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        val scene = keyboard(batches)
        try {
            scene.activate(l10n(Res.string.sui_key_ctrl))
            scene.activate(l10n(Res.string.sui_key_shift))
            scene.type("C")
            assertEquals(streamKeyChord(67, setOf(17, 16)), batches.single())
            scene.activate(l10n(Res.string.sui_key_super))
            scene.type(" ")
            assertEquals(streamKeyChord(32, setOf(91)), batches.last())
            scene.type("x")
            assertEquals(listOf(SunshineInputEvent.Text("x")), batches.last())
            scene.type("\u200B")
            assertEquals(streamKeyChord(8), batches.last())
        } finally {
            scene.close()
        }
    }

    @Test fun physicalBackspaceAndEnterAreNotDuplicatedByTheField() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        val scene = keyboard(batches)
        try {
            scene.field().config[SemanticsActions.RequestFocus].action!!.invoke()
            scene.draw()
            for ((key, code) in listOf(Key.Backspace to 8, Key.Enter to 13, Key.DirectionLeft to 37, Key.F1 to 0x70, Key.Insert to 0x2D)) {
                scene.sendKeyEvent(KeyEvent(key = key, type = KeyEventType.KeyDown))
                scene.sendKeyEvent(KeyEvent(key = key, type = KeyEventType.KeyUp))
                scene.draw()
                assertEquals(streamKeyChord(code), batches.last())
            }
            assertEquals(5, batches.size)
        } finally {
            scene.close()
        }
    }

    @Test fun physicalTypingAfterModifierButtonsStillReachesTheLiveField() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        val scene = keyboard(batches)
        try {
            scene.activate(l10n(Res.string.sui_key_ctrl))
            scene.activate(l10n(Res.string.sui_key_shift))
            scene.typePhysical(Key.C, 'c')
            assertEquals(listOf(streamKeyChord(67, setOf(17, 16))), batches, "A shortcut must not also emit a typed character")
            scene.typePhysical(Key.A, 'a')
            assertEquals(listOf(SunshineInputEvent.Text("a")), batches.last())
            assertEquals(2, batches.size)
        } finally {
            scene.close()
        }
    }

    @Test fun liveInputRequestsNoCorrectionsCapitalizationOrSubmission() {
        assertEquals(false, liveTypingKeyboardOptions.autoCorrectEnabled)
        assertEquals(KeyboardCapitalization.None, liveTypingKeyboardOptions.capitalization)
        assertEquals(KeyboardType.Password, liveTypingKeyboardOptions.keyboardType)
        assertEquals(ImeAction.None, liveTypingKeyboardOptions.imeAction)
    }
}
