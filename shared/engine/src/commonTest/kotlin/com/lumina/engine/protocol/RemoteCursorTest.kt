package com.lumina.engine.protocol

import com.lumina.engine.rust.RustRemoteCursor
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class RemoteCursorTest {
    @Test fun embeddedModeRequiresAnExplicitSuccessfulAuthenticatedReply() = runTest {
        for ((wire, expected) in listOf(
            """{"request_id":"mode","snapshot":{"schema":1,"supported":false,"video_enabled":false,"cursor_presentation":"embedded"}}""" to
                CursorPresentation.Embedded,
            """{"request_id":"mode","snapshot":{"schema":1,"supported":false,"video_enabled":false,"cursor_presentation":"metadata"}}""" to
                CursorPresentation.Metadata,
            """{"request_id":"mode","snapshot":{"schema":1,"supported":true,"video_enabled":true}}""" to CursorPresentation.Unspecified,
            """{"request_id":"mode","error":"unavailable"}""" to CursorPresentation.Unspecified,
            """{"request_id":"mode","snapshot":{"schema":1,"supported":false,"video_enabled":false,"cursor_presentation":"future"}}""" to
                CursorPresentation.Unspecified,
        )) {
            assertEquals(
                expected,
                queryCursorPresentation { action ->
                    assertEquals("""{"type":"snapshot","target":"cursor_presentation"}""", action)
                    wire
                },
            )
        }
    }

    private fun update() = RustRemoteCursor(0, true, .2f, .3f, 1, 1, 0, 0, byteArrayOf(1, 2, 3, -1), false)

    @Test fun positionUpdatesReuseImageAndDisplaySwitchNeverReusesIt() {
        val first = mergeRemoteCursor(null, update())!!
        val position = update().copy(x = .9f, width = 0, height = 0, rgba = byteArrayOf())
        val next = mergeRemoteCursor(first, position)!!
        assertSame(first.shape, next.shape)
        assertEquals(.9f, next.x)
        assertNull(mergeRemoteCursor(first, position.copy(displayIndex = 1)))
    }

    @Test fun resetAndInvalidImagesRestoreFallback() {
        val first = mergeRemoteCursor(null, update())
        assertNull(mergeRemoteCursor(first, update().copy(reset = true)))
        assertNull(mergeRemoteCursor(first, update().copy(width = Int.MAX_VALUE)))
        assertNull(mergeRemoteCursor(first, update().copy(hotspotX = 1)))
        assertNull(mergeRemoteCursor(first, update().copy(x = Float.NaN)))
        assertNull(mergeRemoteCursor(first, update().copy(rgba = byteArrayOf(1))))
        assertNull(mergeRemoteCursor(null, update().copy(rgba = byteArrayOf())))
    }
}
