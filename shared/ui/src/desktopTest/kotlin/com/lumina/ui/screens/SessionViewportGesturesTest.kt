package com.lumina.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import com.lumina.ui.platform.NoOpLuminaHaptics
import com.lumina.ui.viewmodel.session.SessionViewportTransform
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The pinch camera has one owner (the session's viewport controller). These pin the
 * gesture modifier to it: "Fit" sticks and the next pinch starts from it, and pan limits
 * follow the remote resolution without restarting the gesture loop.
 */
@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class SessionViewportGesturesTest {
    private class Harness(frameWidth: Int, frameHeight: Int) {
        /** Mirrors SessionViewportController: synchronous, clamped writes. */
        val owner = MutableStateFlow(SessionViewportTransform())
        val writes = mutableListOf<SessionViewportTransform>()
        val frame = mutableStateOf(IntSize(frameWidth, frameHeight))
        private var time = 0L
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            Box(
                Modifier.fillMaxSize().luminaSpringViewportGestures(
                    enabled = true,
                    transform = owner,
                    haptics = NoOpLuminaHaptics,
                    onViewportTransform = { zoom, panX, panY ->
                        SessionViewportTransform(zoom.coerceIn(1f, 4f), panX, panY).also {
                            owner.value = it
                            writes += it
                        }
                    },
                    frameWidth = frame.value.width,
                    frameHeight = frame.value.height,
                ),
            )
        }

        fun frames(count: Int = 60) {
            repeat(count) {
                Snapshot.sendApplyNotifications()
                time += 16_000_000L
                scene.render(time)
            }
        }

        private fun pointers(type: PointerEventType, left: Offset, right: Offset, pressed: Boolean) {
            time += 16_000_000L
            scene.sendPointerEvent(
                eventType = type,
                pointers = listOf(
                    ComposeScenePointer(PointerId(1), left, pressed, PointerType.Touch),
                    ComposeScenePointer(PointerId(2), right, pressed, PointerType.Touch),
                ),
                timeMillis = time / 1_000_000L,
            )
            scene.render(time)
        }

        /** Two fingers go down at [from], spread to [to], and hold there. */
        fun pinchTo(from: Pair<Offset, Offset>, to: Pair<Offset, Offset>) {
            time += 16_000_000L
            scene.sendPointerEvent(
                eventType = PointerEventType.Press,
                pointers = listOf(ComposeScenePointer(PointerId(1), from.first, true, PointerType.Touch)),
                timeMillis = time / 1_000_000L,
            )
            scene.render(time)
            pointers(PointerEventType.Press, from.first, from.second, true)
            pointers(PointerEventType.Move, to.first, to.second, true)
        }

        fun release(at: Pair<Offset, Offset>) = pointers(PointerEventType.Release, at.first, at.second, false)

        fun close() = scene.close()
    }

    private fun withHarness(frameWidth: Int = 400, frameHeight: Int = 400, block: (Harness) -> Unit) {
        val harness = Harness(frameWidth, frameHeight)
        try {
            harness.frames(2)
            block(harness)
        } finally {
            harness.close()
        }
    }

    @Test
    fun fitStaysFittedAndTheNextPinchStartsFromIt() = withHarness { h ->
        val spread = Offset(100f, 200f) to Offset(300f, 200f)
        h.pinchTo(Offset(150f, 200f) to Offset(250f, 200f), spread)
        h.release(spread)
        h.frames()
        assertEquals(2f, h.owner.value.zoom, 0.05f, "The first pinch doubles the picture")

        // "Fit" from the session controls resets the owner, not the gesture.
        h.owner.value = SessionViewportTransform()
        h.writes.clear()
        h.frames()
        assertEquals(SessionViewportTransform(), h.owner.value, "Fit must not be undone by a stale gesture copy")
        assertTrue(h.writes.isEmpty(), "Nothing may push the previous zoom back after Fit: ${h.writes}")

        // A small pinch now scales from 1x, not from the 2x the gesture last saw.
        h.pinchTo(Offset(150f, 200f) to Offset(250f, 200f), Offset(145f, 200f) to Offset(255f, 200f))
        assertEquals(1.1f, h.owner.value.zoom, 0.02f, "The next pinch must start from the fitted picture")
        h.release(Offset(145f, 200f) to Offset(255f, 200f))
        h.frames()
        assertEquals(1f, h.owner.value.zoom, 0.01f, "A near miss settles back to fitting the screen")
    }

    @Test
    fun aResolutionChangeReclampsTheCurrentPan() = withHarness(frameWidth = 800, frameHeight = 400) { h ->
        // Landscape at 2x may pan sideways by up to 200px in a 400px square.
        h.owner.value = SessionViewportTransform(2f, 150f, 0f)
        h.frames(4)
        assertEquals(SessionViewportTransform(2f, 150f, 0f), h.owner.value)

        // Portrait at the same zoom fills the width exactly: no sideways pan is left.
        h.frame.value = IntSize(400, 800)
        h.frames(4)
        val expected = clampPan(Offset(150f, 0f), 2f, IntSize(400, 400), 400, 800)
        assertEquals(Offset(0f, 0f), expected)
        assertEquals(SessionViewportTransform(2f, expected.x, expected.y), h.owner.value)
    }

    @Test
    fun aPinchAfterAResolutionChangeClampsToTheNewPicture() = withHarness(frameWidth = 800, frameHeight = 400) { h ->
        h.frame.value = IntSize(400, 800)
        h.frames(4)
        // Off-centre pinch: anchoring under the fingers would pan 50px sideways, which the
        // old landscape frame allowed and the portrait one does not.
        h.pinchTo(Offset(100f, 200f) to Offset(200f, 200f), Offset(50f, 200f) to Offset(250f, 200f))
        assertEquals(2f, h.owner.value.zoom, 0.05f)
        assertEquals(0f, h.owner.value.panX, 0.001f, "Pan limits must use the current resolution")
        h.release(Offset(50f, 200f) to Offset(250f, 200f))
        h.frames()
    }
}
