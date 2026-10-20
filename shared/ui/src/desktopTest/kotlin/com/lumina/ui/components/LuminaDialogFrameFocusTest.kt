package com.lumina.ui.components

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.res.Res
import com.lumina.ui.res.cancel
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.awt.Canvas
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.awt.event.KeyEvent as AwtKeyEvent

/** Actual frame/scene focus and pointer dispatch; no host navigation or native input acceptance claim. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class LuminaDialogFrameFocusTest {
    @Test
    fun noneditableFrameOwnsFocusEscapeStaysLocalAndPointerCloseWorks() {
        Fixture(editable = false).use { fixture ->
            fixture.show()
            assertTrue(
                fixture.dialogNodes().any {
                    it.config.getOrNull(SemanticsProperties.Focused) == true
                },
                "A read-only frame needs an initial focus target",
            )
            assertTrue(fixture.dialogNodes().none { it.config.getOrNull(SemanticsActions.SetText) != null })
            fixture.key(Key.A)
            assertTrue(fixture.visible)
            assertTrue(fixture.backgroundKeys.isEmpty(), "Modal keys must not reach the background input target")
            fixture.key(Key.Escape)
            assertFalse(fixture.visible)
            assertEquals(1, fixture.dismissals)
            assertEquals(1, fixture.scene.semanticsOwners.size)
            assertTrue(fixture.backgroundKeys.isEmpty())

            fixture.show()
            fixture.pointerClose()
            assertFalse(fixture.visible)
            assertEquals(2, fixture.dismissals, "The actual header close button remains clickable")
            assertEquals(1, fixture.scene.semanticsOwners.size)
        }
    }

    @Test
    fun editableChildRetainsItsAutofocusAfterFrameAdmissionAndBodyUpdates() {
        Fixture(editable = true).use { fixture ->
            fixture.show()
            assertTrue(fixture.field().config.getOrNull(SemanticsProperties.Focused) == true)
            fixture.typeCharacter(Key.A, 'a')
            assertEquals("a", fixture.field().config[SemanticsProperties.EditableText].text)
            fixture.bodyLabel = "Transfer complete"
            fixture.draw()
            assertTrue(
                fixture.field().config.getOrNull(SemanticsProperties.Focused) == true,
                "Status recomposition must not steal the child’s focus",
            )
            fixture.typeCharacter(Key.B, 'b')
            assertEquals("ab", fixture.field().config[SemanticsProperties.EditableText].text)
            fixture.key(Key.Escape)
            assertFalse(fixture.visible, "The same synthetic Escape also reaches a focused editable child")
            assertEquals(1, fixture.dismissals)
            assertTrue(fixture.backgroundKeys.isEmpty())
        }
    }

    @Test
    fun busyFrameKeepsEscapeLocalUntilDismissalIsAllowed() {
        Fixture(editable = false).use { fixture ->
            fixture.busy = true
            fixture.show()
            fixture.key(Key.Escape)
            assertTrue(fixture.visible)
            assertEquals(0, fixture.dismissals)
            assertTrue(fixture.backgroundKeys.isEmpty())
            fixture.busy = false
            fixture.draw()
            fixture.key(Key.Escape)
            assertFalse(fixture.visible)
            assertEquals(1, fixture.dismissals)
        }
    }

    private class Fixture(private val editable: Boolean) : AutoCloseable {
        var visible by mutableStateOf(false)
        var busy by mutableStateOf(false)
        var bodyLabel by mutableStateOf("Transfer details")
        private var fieldValue by mutableStateOf("")
        var dismissals = 0
        val backgroundKeys = mutableListOf<KeyEvent>()
        private var frameTime = System.nanoTime()
        val scene = ImageComposeScene(840, 600, Density(1f)) {
            LuminaTheme {
                val backgroundFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) { backgroundFocus.requestFocus() }
                Box(
                    Modifier.fillMaxSize().focusRequester(backgroundFocus).onPreviewKeyEvent {
                        backgroundKeys.add(it)
                        true
                    }.focusable(),
                ) {
                    Text("Background desktop input")
                }
                if (visible) {
                    LuminaConnectionDialog(
                        title = "File details",
                        onDismiss = {
                            visible = false
                            dismissals++
                        },
                        busy = busy,
                    ) {
                        Text(bodyLabel)
                        if (editable) {
                            ConnectionFormField(
                                value = fieldValue,
                                onValueChange = { fieldValue = it },
                                label = "Destination",
                                autoFocus = true,
                            )
                        }
                    }
                }
            }
        }

        init {
            draw()
        }
        fun show() {
            visible = true
            draw()
        }
        fun draw() {
            repeat(8) {
                Snapshot.sendApplyNotifications()
                frameTime += 16_666_667L
                scene.render(frameTime).close()
            }
        }
        private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun dialogNodes() = scene.semanticsOwners.map { descendants(it.rootSemanticsNode) }.single { owner ->
            owner.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "File details" } == true }
        }
        fun field() = dialogNodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        fun key(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
            draw()
        }
        fun pointerClose() {
            val close = dialogNodes().single { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    descendants(node).any {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.cancel)) == true
                    }
            }
            scene.sendPointerEvent(PointerEventType.Press, close.boundsInRoot.center, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, close.boundsInRoot.center, type = PointerType.Mouse)
            draw()
        }
        fun typeCharacter(key: Key, character: Char) {
            scene.sendKeyEvent(KeyEvent(key = key, type = KeyEventType.KeyDown, codePoint = character.code))
            // Desktop fields consume KEY_TYPED between down/up. This scene event has no native peer or OS dispatch.
            scene.sendKeyEvent(
                KeyEvent(
                    key = key,
                    type = KeyEventType.Unknown,
                    codePoint = character.code,
                    nativeEvent = AwtKeyEvent(Canvas(), AwtKeyEvent.KEY_TYPED, 0L, 0, AwtKeyEvent.VK_UNDEFINED, character),
                ),
            )
            scene.sendKeyEvent(KeyEvent(key = key, type = KeyEventType.KeyUp, codePoint = character.code))
            draw()
        }
        override fun close() = scene.close()
    }
}
