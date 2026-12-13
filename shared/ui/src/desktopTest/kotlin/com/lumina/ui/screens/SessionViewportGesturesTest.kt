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
        val scrolls = mutableListOf<Offset>()
        val writes = mutableListOf<SessionViewportTransform>()
        val frame = mutableStateOf(IntSize(frameWidth, frameHeight))
        private var time = 0L
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            Box(
                Modifier.fillMaxSize().luminaSpringViewportGestures(
                    enabled = true,
                    transform = owner,
                    onScroll = { dx, dy -> scrolls += Offset(dx, dy) },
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

        /** The two fingers already down move to [to]. */
        fun moveTo(to: Pair<Offset, Offset>) = pointers(PointerEventType.Move, to.first, to.second, true)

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
    fun parallelSwipeScrollsOnlyWhileFitted() = withHarness { h ->
        val from = Offset(100f, 200f) to Offset(300f, 200f)
        val to = Offset(100f, 176f) to Offset(300f, 176f)
        h.pinchTo(from, to)
        h.release(to)
        assertEquals(listOf(Offset(0f, 0.5f)), h.scrolls)
        assertTrue(h.writes.isEmpty())

        h.owner.value = SessionViewportTransform(2f, 0f, 0f)
        h.frames()
        h.pinchTo(from, to)
        h.release(to)
        assertEquals(1, h.scrolls.size)
        assertEquals(-24f, h.owner.value.panY, 0.01f)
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
        h.pinchTo(Offset(100f, 200f) to Offset(300f, 200f), Offset(90f, 200f) to Offset(310f, 200f))
        assertEquals(1.1f, h.owner.value.zoom, 0.02f, "The next pinch must start from the fitted picture")
        h.release(Offset(90f, 200f) to Offset(310f, 200f))
        h.frames()
        assertEquals(1.1f, h.owner.value.zoom, 0.02f, "Lifting the fingers leaves the picture where they put it")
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

    @Test
    fun restingFingersThatJitterDoNotZoom() = withHarness { h ->
        // Two fingers land and wobble by a few pixels, under the touch slop.
        val down = Offset(150f, 200f) to Offset(250f, 200f)
        h.pinchTo(down, Offset(148f, 201f) to Offset(253f, 199f))
        h.moveTo(Offset(151f, 199f) to Offset(249f, 202f))
        assertEquals(SessionViewportTransform(), h.owner.value, "Jitter under the slop must not move the picture")
        h.release(Offset(151f, 199f) to Offset(249f, 202f))
        h.frames()
    }

    @Test
    fun aTwoFingerPanHoldsTheZoom() = withHarness { h ->
        h.owner.value = SessionViewportTransform(2f, 0f, 0f)
        h.frames(2)
        // The fingers travel together; their spread drifts a little, as real fingers do.
        val down = Offset(150f, 200f) to Offset(250f, 200f)
        h.pinchTo(down, Offset(130f, 200f) to Offset(230f, 200f))
        h.moveTo(Offset(100f, 200f) to Offset(212f, 200f))
        assertEquals(2f, h.owner.value.zoom, 0.001f, "A pan must not zoom on a small spread drift")
        assertTrue(h.owner.value.panX < 0f, "The picture follows the fingers: ${h.owner.value}")
        // A deliberate spread during the same gesture still zooms.
        h.moveTo(Offset(60f, 200f) to Offset(260f, 200f))
        assertTrue(h.owner.value.zoom > 2.5f, "A clear pinch zooms: ${h.owner.value}")
        h.release(Offset(60f, 200f) to Offset(260f, 200f))
        h.frames()
    }
}
