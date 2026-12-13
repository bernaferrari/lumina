package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_use_lumina_s_keyboard
import com.lumina.ui.res.sui_key_ctrl
import com.lumina.ui.res.sui_key_shift
import com.lumina.ui.res.sui_key_space
import com.lumina.ui.res.sui_key_super
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

/** Exercise the production field and key buttons, rather than a transcription of their logic. */
@OptIn(ExperimentalComposeUiApi::class)
class CompanionTypingStripInteractionTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        repeat(4) { render(System.nanoTime() + it * 16_000_000L) }
    }
    private fun ImageComposeScene.activate(label: String) {
        nodes().single {
            (
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true ||
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                ) &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }.config[SemanticsActions.OnClick].action!!.invoke()
        draw()
    }
    private fun ImageComposeScene.type(text: String) {
        nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
            .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
        draw()
    }
    private fun keyboard(batches: MutableList<List<SunshineInputEvent>>) = ImageComposeScene(440, 380, Density(1f)) {
        LuminaTheme { CompanionTypingStrip(true, batches::add, null, {}) }
    }.apply { draw() }

    @Test fun arrowsStayVisibleOnTheStripAndFormALaptopClusterOnTheVirtualKeyboard() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        for (width in listOf(320, 390, 440)) {
            val scene = ImageComposeScene(width, 400, Density(1f)) {
                LuminaTheme { CompanionTypingStrip(true, batches::add, {}, {}) }
            }
            try {
                scene.draw()
                fun arrows() = listOf("←", "↑", "↓", "→").map { glyph ->
                    scene.nodes().single { node ->
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == glyph } == true
                    }.boundsInRoot
                }
                fun preview(mode: String) {
                    File("build/outputs/fine-control/keyboard-$mode-$width.png").apply {
                        parentFile.mkdirs()
                        writeBytes(scene.render().encodeToData()!!.bytes)
                    }
                }
                preview("strip")
                val strip = arrows()
                assertTrue(strip.all { it.left >= 0 && it.right <= width && it.bottom <= 106f && it.center.y == strip.first().center.y })
                assertTrue(strip.zipWithNext().all { (left, right) -> left.right <= right.left })
                scene.activate(l10n(Res.string.session_use_lumina_s_keyboard))
                preview("virtual")
                val (left, up, down, right) = arrows()
                assertTrue(up.bottom <= down.top && left.right <= down.left && down.right <= right.left)
                assertEquals(up.center.x, down.center.x, 1f)
                assertTrue(right.bottom <= 380f)
                scene.activate("↑")
                assertEquals(streamKeyChord(38), batches.last())
            } finally {
                scene.close()
            }
        }
    }

    @Test fun phoneFieldPreservesEmojiAndConsumesSuperSpace() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        val scene = keyboard(batches)
        try {
            scene.type("Olá 😀")
            assertEquals(listOf(SunshineInputEvent.Text("Olá 😀")), batches.single())
            batches.clear()
            scene.activate(l10n(Res.string.sui_key_ctrl))
            scene.activate(l10n(Res.string.sui_key_shift))
            scene.type("C")
            assertEquals(streamKeyChord(67, setOf(17, 16)), batches.single())
            batches.clear()
            scene.activate(l10n(Res.string.sui_key_super))
            scene.type(" ")
            assertEquals(streamKeyChord(32, setOf(91)), batches.single())
            scene.type("x")
            assertEquals(listOf(SunshineInputEvent.Text("x")), batches.last())
        } finally {
            scene.close()
        }
    }

    @Test fun customKeyboardSendsCtrlShiftCAndSuperSpace() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        val scene = keyboard(batches)
        try {
            scene.activate(l10n(Res.string.session_use_lumina_s_keyboard))
            scene.activate(l10n(Res.string.sui_key_ctrl))
            scene.activate(l10n(Res.string.sui_key_shift))
            scene.activate("C")
            assertEquals(streamKeyChord(67, setOf(17, 16)), batches.single())
            scene.activate(l10n(Res.string.sui_key_super))
            scene.activate(l10n(Res.string.sui_key_space))
            assertEquals(streamKeyChord(32, setOf(91)), batches.last())
            scene.activate("x")
            assertEquals(listOf(SunshineInputEvent.Text("x")), batches.last())
        } finally {
            scene.close()
        }
    }

    @Test fun largePhonePasteIsBoundedPerPayloadAndPerTransportBatch() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        val scene = keyboard(batches)
        try {
            val text = "😀".repeat(16 * 1024 * 9)
            scene.type(text)
            assertTrue(batches.size > 1)
            assertTrue(batches.all { it.size <= 32 })
            val payloads = batches.flatten().map { (it as SunshineInputEvent.Text).text }
            assertTrue(payloads.all { it.encodeToByteArray().size <= 16 * 1024 })
            assertEquals(text, payloads.joinToString(""))
        } finally {
            scene.close()
        }
    }

    @Test fun phoneShiftArrowIsAReleasedSelectionChord() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        val scene = keyboard(batches)
        try {
            scene.activate(l10n(Res.string.sui_key_shift))
            scene.activate("←")
            assertEquals(streamKeyChord(37, setOf(16)), batches.single())
            scene.type("c")
            assertEquals(listOf(SunshineInputEvent.Text("c")), batches.last())
        } finally {
            scene.close()
        }
    }
}
