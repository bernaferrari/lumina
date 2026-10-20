package com.lumina.ui.components.session

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_arrow_right
import com.lumina.ui.res.sui_key_ctrl
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class RemoteKeyHoldTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun heldArrowRepeatsAndReleaseDoesNotAddADuplicateStroke() {
        val chords = mutableListOf<List<SunshineInputEvent>>()
        var enabled by mutableStateOf(true)
        val scene = ImageComposeScene(390, 220, Density(1f)) { LuminaTheme { RemoteKeyAccessory("host", enabled, chords::add) } }
        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render()
        }
        try {
            draw()
            val arrow = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_arrow_right)) ==
                        true
                }
            val point = arrow.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            val deadline = System.nanoTime() + 1_300_000_000L
            while (System.nanoTime() < deadline && chords.size < 3) {
                Thread.sleep(20)
                draw()
            }
            assertTrue(chords.size >= 3, "Holding an arrow must repeat balanced remote strokes")
            val heldCount = chords.size
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
            Thread.sleep(150)
            draw()
            assertEquals(heldCount, chords.size, "Release must stop repeat without a second click action")
            assertTrue(chords.all { it == streamKeyChord(0x27) })
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
            assertEquals(heldCount + 1, chords.size, "A following short tap must still send exactly once")
            val ctrl = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.sui_key_ctrl)) == true }
            ctrl.config[SemanticsActions.OnClick].action!!.invoke()
            draw()
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            repeat(30) {
                Thread.sleep(20)
                draw()
            }
            assertEquals(heldCount + 1, chords.size, "Modified shortcuts must not auto-repeat")
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
            assertEquals(streamKeyChord(0x27, setOf(0xA2)), chords.last())
            assertEquals(heldCount + 2, chords.size)
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            repeat(30) {
                Thread.sleep(20)
                draw()
            }
            assertTrue(chords.size > heldCount + 2, "One-shot modifiers clear for the following held key")
            val modifiedDuringHold = chords.size
            ctrl.config[SemanticsActions.OnClick].action!!.invoke()
            // An input callback can change selection before the next recomposition.
            // Queue a repeat during that gap; it must not consume the new modifier.
            Thread.sleep(90)
            draw()
            repeat(8) {
                Thread.sleep(20)
                draw()
            }
            assertEquals(modifiedDuringHold, chords.size, "Selecting a modifier during a hold must stop repeat")
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
            assertEquals(modifiedDuringHold, chords.size, "Releasing must not emit a new modified chord")
            ctrl.config[SemanticsActions.OnClick].action!!.invoke()
            draw()
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            repeat(30) {
                Thread.sleep(20)
                draw()
            }
            enabled = false
            draw()
            val disabledCount = chords.size
            repeat(8) {
                Thread.sleep(20)
                draw()
            }
            assertEquals(disabledCount, chords.size, "Permission loss must cancel a held repeat")
        } finally {
            scene.close()
        }
    }
}
