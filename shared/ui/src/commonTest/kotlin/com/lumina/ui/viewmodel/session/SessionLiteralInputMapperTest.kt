package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.sunshine.SunshineInputEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The video-free input route maps the remote's Sunshine-shaped events onto the
 * engine's wire events: button indices and key codes pass through unchanged
 * (both wires use 0 left / 1 right / 2 middle and Windows virtual-key codes),
 * absolute positions scale into the host's default reference frame, and
 * relative motion accumulates onto a tracked cursor.
 */
class SessionLiteralInputMapperTest {
    @Test fun absoluteMovesScaleIntoTheReferenceFrameAndClampAtTheEdges() {
        val mapper = SessionLiteralInputMapper()
        assertEquals(
            InputEvent.MouseMove(0, 0, SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT),
            mapper.apply(SunshineInputEvent.MoveAbsolute(0f, 0f)),
        )
        assertEquals(
            InputEvent.MouseMove(
                SESSION_INPUT_REFERENCE_WIDTH - 1,
                SESSION_INPUT_REFERENCE_HEIGHT - 1,
                SESSION_INPUT_REFERENCE_WIDTH,
                SESSION_INPUT_REFERENCE_HEIGHT,
            ),
            mapper.apply(SunshineInputEvent.MoveAbsolute(1f, 1f)),
        )
        assertEquals(
            InputEvent.MouseMove(960, 540, SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT),
            mapper.apply(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f)),
        )
        // Out-of-range normalized input clamps instead of landing off-screen.
        assertEquals(
            InputEvent.MouseMove(SESSION_INPUT_REFERENCE_WIDTH - 1, 0, SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT),
            mapper.apply(SunshineInputEvent.MoveAbsolute(7f, -7f)),
        )
    }

    @Test fun relativeMovesAccumulateOntoTheTrackedCursorAndClamp() {
        val mapper = SessionLiteralInputMapper()
        assertEquals(
            InputEvent.MouseMove(970, 544, SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT),
            mapper.apply(SunshineInputEvent.MoveRelative(10.6f, 4.9f)),
        )
        assertEquals(
            InputEvent.MouseMove(980, 549, SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT),
            mapper.apply(SunshineInputEvent.MoveRelative(10f, 5f)),
        )
        // A long blind drag stops at the frame edge rather than leaving it.
        var last: InputEvent.MouseMove? = null
        repeat(1000) { last = mapper.apply(SunshineInputEvent.MoveRelative(50f, 0f)) as InputEvent.MouseMove }
        assertEquals(SESSION_INPUT_REFERENCE_WIDTH - 1, last?.x)
    }

    @Test fun buttonsScrollsKeysAndTextPassThroughOnTheSharedWireSpace() {
        val mapper = SessionLiteralInputMapper()
        assertEquals(InputEvent.MouseButton(1, true), mapper.apply(SunshineInputEvent.Button(1, true)))
        assertEquals(InputEvent.MouseButton(2, false), mapper.apply(SunshineInputEvent.Button(2, false)))
        assertEquals(InputEvent.MouseScroll(3, -4), mapper.apply(SunshineInputEvent.Scroll(3.2f, -4.7f)))
        assertEquals(InputEvent.Key(0x0D, true), mapper.apply(SunshineInputEvent.Key(0x0D, true)))
        assertEquals(InputEvent.Text("café"), mapper.apply(SunshineInputEvent.Text("café")))
        // Fractional ticks below one whole unit are retained, not dropped.
        assertNull(mapper.apply(SunshineInputEvent.Scroll(0.5f, 0f)))
        assertEquals(InputEvent.MouseScroll(1, 0), mapper.apply(SunshineInputEvent.Scroll(0.5f, 0f)))
    }

    /**
     * Reviewer repro table, mirrored exactly: from the 1920×1080 center
     * (x=960), fractional relative motion must accumulate in Float. The old
     * Int cursor truncated +0.25 px away every event (stuck at 960) and shed a
     * whole pixel per −0.25 px event (down to 860).
     */
    @Test fun fractionalRelativeMovesKeepTheirRemaindersBetweenEvents() {
        val east = SessionLiteralInputMapper()
        var last: InputEvent.MouseMove? = null
        repeat(100) { last = east.apply(SunshineInputEvent.MoveRelative(0.25f, 0f)) as InputEvent.MouseMove }
        assertEquals(985, last?.x, "100 × +0.25 px from 960 emits the final position 985")

        val west = SessionLiteralInputMapper()
        repeat(100) { last = west.apply(SunshineInputEvent.MoveRelative(-0.25f, 0f)) as InputEvent.MouseMove }
        assertEquals(935, last?.x, "100 × −0.25 px from 960 emits the final position 935")

        val shortEast = SessionLiteralInputMapper()
        repeat(4) { last = shortEast.apply(SunshineInputEvent.MoveRelative(0.25f, 0f)) as InputEvent.MouseMove }
        assertEquals(961, last?.x, "4 × +0.25 px from 960 emits 961")

        val shortWest = SessionLiteralInputMapper()
        repeat(4) { last = shortWest.apply(SunshineInputEvent.MoveRelative(-0.25f, 0f)) as InputEvent.MouseMove }
        assertEquals(959, last?.x, "4 × −0.25 px from 960 emits 959")
    }

    /** Reviewer repro: 100 fractional scrolls of +0.25 must emit 25 accumulated units. */
    @Test fun fractionalScrollAccumulatesWholeTicksAndKeepsTheRemainder() {
        val mapper = SessionLiteralInputMapper()
        var emittedUnits = 0
        repeat(100) {
            val scroll = mapper.apply(SunshineInputEvent.Scroll(0f, 0.25f)) as? InputEvent.MouseScroll
            if (scroll != null) {
                assertEquals(1, scroll.deltaY, "each accumulated tick is exactly one unit")
                emittedUnits += scroll.deltaY
            }
        }
        assertEquals(25, emittedUnits)
    }

    @Test fun mixedSignScrollStaysSymmetricAroundZero() {
        val mapper = SessionLiteralInputMapper()
        val ticks = buildList {
            repeat(4) { add(mapper.apply(SunshineInputEvent.Scroll(0f, 0.25f))) }
            repeat(4) { add(mapper.apply(SunshineInputEvent.Scroll(0f, -0.25f))) }
        }.filterNotNull()
        assertEquals(listOf(InputEvent.MouseScroll(0, 1), InputEvent.MouseScroll(0, -1)), ticks)
    }

    @Test fun customReferenceFrameMapsAbsoluteMovesAndResetsOnDimensionChange() {
        val mapper = SessionLiteralInputMapper(referenceWidth = 1280, referenceHeight = 720)
        assertEquals(
            InputEvent.MouseMove(640, 360, 1280, 720),
            mapper.apply(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f)),
            "a 1280×720 reference maps the center touch to (640, 360)",
        )
        mapper.apply(SunshineInputEvent.MoveRelative(100f, 40f))

        assertTrue(mapper.updateReference(2560, 1440), "a real geometry change bumps the tracked frame")
        assertEquals(
            InputEvent.MouseMove(1280, 720, 2560, 1440),
            mapper.apply(SunshineInputEvent.MoveRelative(0f, 0f)),
            "the tracked cursor re-initializes at the new frame’s center",
        )
        assertFalse(mapper.updateReference(2560, 1440), "an unchanged geometry resets nothing")
        assertFalse(mapper.updateReference(0, 1440), "degenerate geometry is ignored")
    }

    @Test fun dimensionChangeClearsTheScrollRemainder() {
        val mapper = SessionLiteralInputMapper()
        assertNull(mapper.apply(SunshineInputEvent.Scroll(0f, 0.5f)))
        assertTrue(mapper.updateReference(1280, 720))
        assertNull(
            mapper.apply(SunshineInputEvent.Scroll(0f, 0.5f)),
            "the old frame’s remainder died with it",
        )
        assertEquals(InputEvent.MouseScroll(0, 1), mapper.apply(SunshineInputEvent.Scroll(0f, 0.5f)))
    }

    @Test fun applyAllKeepsBatchOrder() {
        val events = SessionLiteralInputMapper().applyAll(
            listOf(
                SunshineInputEvent.MoveAbsolute(0.25f, 0.75f),
                SunshineInputEvent.Button(0, true),
                SunshineInputEvent.Button(0, false),
            ),
        )
        assertEquals(
            listOf(
                InputEvent.MouseMove(480, 810, SESSION_INPUT_REFERENCE_WIDTH, SESSION_INPUT_REFERENCE_HEIGHT),
                InputEvent.MouseButton(0, true),
                InputEvent.MouseButton(0, false),
            ),
            events,
        )
    }
}
