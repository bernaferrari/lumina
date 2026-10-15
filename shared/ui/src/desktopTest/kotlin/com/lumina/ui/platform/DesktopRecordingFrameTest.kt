package com.lumina.ui.platform

import com.lumina.engine.protocol.VideoFrame
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class DesktopRecordingFrameTest {
    @Test fun nativeNoticesMaterializeThePixelsAndTheirActualTimestamp() {
        val notice = VideoFrame(1, 1, 100, ByteArray(0), 4, nativeSessionGeneration = 7)
        val expected = byteArrayOf(1, 2, 3, -1)
        val frame = assertNotNull(
            materializeDesktopRecordingFrame(notice) { request, destination, capacity ->
                assertSame(notice, request)
                assertEquals(4L, capacity)
                destination.write(0, expected, 0, expected.size)
                150L
            },
        )
        assertEquals(150L, frame.timestampUs)
        assertContentEquals(expected, frame.data)
        assertNull(materializeDesktopRecordingFrame(notice) { _, _, _ -> null }, "Retired native session must not publish pixels")
    }

    @Test fun copiedFramesDoNotReadNativePixels() {
        val copied = VideoFrame(1, 1, 1, ByteArray(4), 4)
        assertSame(copied, materializeDesktopRecordingFrame(copied) { _, _, _ -> error("unexpected native read") })
        assertNull(materializeDesktopRecordingFrame(copied.copy(data = ByteArray(0))) { _, _, _ -> error("missing lease") })
    }
}
