package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.sunshine.SunshineInputEvent
import kotlin.test.Test
import kotlin.test.assertEquals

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
            InputEvent.MouseMove(0, 0),
            mapper.apply(SunshineInputEvent.MoveAbsolute(0f, 0f)),
        )
        assertEquals(
            InputEvent.MouseMove(SESSION_INPUT_REFERENCE_WIDTH - 1, SESSION_INPUT_REFERENCE_HEIGHT - 1),
            mapper.apply(SunshineInputEvent.MoveAbsolute(1f, 1f)),
        )
        assertEquals(
            InputEvent.MouseMove(960, 540),
            mapper.apply(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f)),
        )
        // Out-of-range normalized input clamps instead of landing off-screen.
        assertEquals(
            InputEvent.MouseMove(SESSION_INPUT_REFERENCE_WIDTH - 1, 0),
            mapper.apply(SunshineInputEvent.MoveAbsolute(7f, -7f)),
        )
    }

    @Test fun relativeMovesAccumulateOntoTheTrackedCursorAndClamp() {
        val mapper = SessionLiteralInputMapper()
        assertEquals(
            InputEvent.MouseMove(970, 544),
            mapper.apply(SunshineInputEvent.MoveRelative(10.6f, 4.9f)),
        )
        assertEquals(
            InputEvent.MouseMove(980, 549),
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
                InputEvent.MouseMove(480, 810),
                InputEvent.MouseButton(0, true),
                InputEvent.MouseButton(0, false),
            ),
            events,
        )
    }
}
