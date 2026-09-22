package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.theme.LuminaTheme
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class LuminaPixelWordmarkTest {
    private fun ImageComposeScene.frame(): ByteArray {
        Snapshot.sendApplyNotifications()
        return render(System.nanoTime()).encodeToData()!!.bytes
    }

    @Test fun integratedHeaderDrivesLetterRippleAndCircularWakeFromBothLettersAndMargins() {
        for (point in listOf(Offset(300f, 34f), Offset(5f, 34f))) {
            val scene = ImageComposeScene(600, 100, Density(1f)) {
                LuminaTheme { Surface(color = MaterialTheme.colorScheme.background) { OmarchyEditorialHero(1, false, {}) } }
            }
            try {
                val resting = ImageIO.read(ByteArrayInputStream(scene.frame()))
                scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
                val pressedBytes = scene.frame()
                val pressed = ImageIO.read(ByteArrayInputStream(pressedBytes))
                var lettersChanged = false
                var backgroundChanged = false
                for (y in 0 until 68) {
                    for (x in 0 until 600) {
                        if (resting.getRGB(x, y) != pressed.getRGB(x, y)) {
                            if (x in 210..389 && y in 16..51) lettersChanged = true else backgroundChanged = true
                        }
                    }
                }
                assertTrue(lettersChanged, "Even a margin press must reach the actual letter pixels: $point")
                assertTrue(backgroundChanged, "The same press must activate the surrounding circular wake: $point")
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                    File(path).mkdirs()
                    File(path, "unified-header-pressed-${point.x.toInt()}.png").writeBytes(pressedBytes)
                }
                scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun integratedHeaderRespectsReducedMotionAndExcludesAddButton() {
        for (reduced in listOf(false, true)) {
            val scale = object : MotionDurationScale {
                override val scaleFactor = if (reduced) 0f else 1f
            }
            var additions = 0
            val scene = ImageComposeScene(600, 320, Density(1f), coroutineContext = scale) {
                LuminaTheme { Surface(color = MaterialTheme.colorScheme.background) { OmarchyEditorialHero(0, true, { additions++ }) } }
            }
            try {
                val resting = scene.frame()
                if (reduced) {
                    scene.sendPointerEvent(PointerEventType.Press, Offset(300f, 53f), type = PointerType.Touch)
                    assertContentEquals(resting, scene.frame())
                    scene.sendPointerEvent(PointerEventType.Move, Offset(5f, 50f), type = PointerType.Touch)
                    assertContentEquals(resting, scene.frame())
                    scene.sendPointerEvent(PointerEventType.Release, Offset(5f, 50f), type = PointerType.Touch)
                    assertContentEquals(resting, scene.frame())
                }
                fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
                val add = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.first { node ->
                    node.config.getOrNull(SemanticsActions.OnClick) != null &&
                        descendants(node).any {
                            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Add computer" } == true
                        }
                }
                val before = ImageIO.read(ByteArrayInputStream(scene.frame()))
                scene.sendPointerEvent(PointerEventType.Press, add.boundsInRoot.center, type = PointerType.Touch)
                val during = ImageIO.read(ByteArrayInputStream(scene.frame()))
                for (y in 0 until 106) for (x in 0 until 600) assertEquals(before.getRGB(x, y), during.getRGB(x, y))
                scene.sendPointerEvent(PointerEventType.Release, add.boundsInRoot.center, type = PointerType.Touch)
                scene.frame()
                assertEquals(1, additions)
            } finally {
                scene.close()
            }
        }
    }

    @Test fun pressAndDragDeflectOriginalLettersThenReleaseSettlesWithoutAnAction() {
        val scene = ImageComposeScene(350, 70, Density(1f)) {
            LuminaTheme { LuminaPixelWordmark(Modifier.fillMaxSize()) }
        }
        try {
            val resting = scene.frame()
            scene.sendPointerEvent(PointerEventType.Press, Offset(140f, 35f), type = PointerType.Touch)
            val pressed = scene.frame()
            assertFalse(resting.contentEquals(pressed), "Press should gently deflect the lettering")
            scene.sendPointerEvent(PointerEventType.Move, Offset(230f, 30f), type = PointerType.Touch)
            val dragged = scene.frame()
            assertFalse(pressed.contentEquals(dragged), "The ripple should follow the pointer")
            scene.sendPointerEvent(PointerEventType.Release, Offset(230f, 30f), type = PointerType.Touch)
            val deadline = System.nanoTime() + 600_000_000L
            var settled = scene.frame()
            while (!resting.contentEquals(settled) && System.nanoTime() < deadline) {
                Thread.sleep(8)
                settled = scene.frame()
            }
            assertContentEquals(resting, settled, "The logo must settle back exactly with no idle loop")
            fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
            val logo = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Lumina") == true
            }
            assertNull(logo.config.getOrNull(SemanticsActions.OnClick), "Decorative motion must not become a fake button")
            assertEquals(350f, logo.boundsInRoot.width)
            assertEquals(70f, logo.boundsInRoot.height)
        } finally {
            scene.close()
        }
    }

    @Test fun reducedMotionDisablesDirectDeflectionAsWellAsSettling() {
        val reduced = object : MotionDurationScale {
            override val scaleFactor = 0f
        }
        val scene = ImageComposeScene(350, 70, Density(1f), coroutineContext = reduced) {
            LuminaTheme { LuminaPixelWordmark(Modifier.fillMaxSize()) }
        }
        try {
            val resting = scene.frame()
            scene.sendPointerEvent(PointerEventType.Press, Offset(140f, 35f), type = PointerType.Touch)
            assertContentEquals(resting, scene.frame())
            scene.sendPointerEvent(PointerEventType.Move, Offset(230f, 30f), type = PointerType.Touch)
            assertContentEquals(resting, scene.frame())
            scene.sendPointerEvent(PointerEventType.Release, Offset(230f, 30f), type = PointerType.Touch)
            assertContentEquals(resting, scene.frame())
        } finally {
            scene.close()
        }
    }

    @Test fun draggingLogoStillScrollsItsParent() {
        var scrollPosition = 0
        val scene = ImageComposeScene(350, 140, Density(1f)) {
            LuminaTheme {
                val scroll = rememberScrollState()
                scrollPosition = scroll.value
                Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                    OmarchyEditorialHero(1, false, {})
                    Spacer(Modifier.height(800.dp))
                }
            }
        }
        try {
            scene.frame()
            scene.sendPointerEvent(PointerEventType.Press, Offset(170f, 60f), type = PointerType.Touch)
            scene.frame()
            for (y in listOf(45f, 25f, 5f, -15f)) {
                scene.sendPointerEvent(PointerEventType.Move, Offset(170f, y), type = PointerType.Touch)
                scene.frame()
            }
            scene.sendPointerEvent(PointerEventType.Release, Offset(170f, -15f), type = PointerType.Touch)
            scene.frame()
            assertTrue(scrollPosition > 0, "Logo observation must leave parent scrolling functional")
        } finally {
            scene.close()
        }
    }
}
