package com.lumina.engine.vnc

import com.lumina.engine.protocol.UnavailableProtocolOperation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class VncPresentedViewportTest {
    @Test
    fun inputUsesOnlyTheViewportTheViewerActuallyDrew() {
        val viewport = VncPresentedViewport()
        val delivered = mutableListOf<ULong>()
        viewport.recordFrame(1uL, 100L) {}
        assertFailsWith<UnavailableProtocolOperation> { viewport.send(100L, delivered::add) }
        viewport.notePresented(100L)
        viewport.send(100L, delivered::add)

        viewport.beginChange()
        viewport.recordFrame(1uL, 200L) {}
        viewport.notePresented(200L)
        assertNull(viewport.presentedTimestamp())

        viewport.recordFrame(2uL, 300L) {}
        viewport.notePresented(200L)
        assertFailsWith<UnavailableProtocolOperation> { viewport.send(200L, delivered::add) }
        viewport.notePresented(300L)
        assertFailsWith<UnavailableProtocolOperation> { viewport.send(200L, delivered::add) }
        viewport.send(300L, delivered::add)
        assertEquals(listOf(1uL, 2uL), delivered)
    }
}
