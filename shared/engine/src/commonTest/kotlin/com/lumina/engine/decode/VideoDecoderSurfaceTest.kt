package com.lumina.engine.decode

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VideoDecoderSurfaceTest {
    @Test
    fun disposingRetiredSurfaceDoesNotDetachReplacementViewer() {
        var replacementDetachCount = 0
        val oldSurface = Any()
        val replacementSurface = Any()
        val old = VideoDecoderSurface.register(101, { _, _, _ -> }, {})
        val replacement = VideoDecoderSurface.register(102, { _, _, _ -> }, { replacementDetachCount++ })
        try {
            VideoDecoderSurface.attach(101, oldSurface, 1920, 1080)
            VideoDecoderSurface.attach(102, replacementSurface, 1920, 1080)
            VideoDecoderSurface.detach(101, oldSurface)
            old.close()
            VideoDecoderSurface.detach(102, oldSurface)
            assertEquals(0, replacementDetachCount, "Retired UI detached the replacement viewer")
            VideoDecoderSurface.detach(102, replacementSurface)
            assertEquals(1, replacementDetachCount)
        } finally {
            old.close()
            replacement.close()
        }
    }

    @Test
    fun staleRegistrationAndSurfaceCannotRetireNewBindingForSameOwner() {
        var attachments = 0
        var detachments = 0
        val oldSurface = Any()
        val freshSurface = Any()
        val old = VideoDecoderSurface.register(103, { _, _, _ -> }, {})
        VideoDecoderSurface.attach(103, oldSurface, 800, 600)
        val fresh = VideoDecoderSurface.register(103, { _, _, _ -> attachments++ }, { detachments++ })
        try {
            VideoDecoderSurface.attach(103, freshSurface, 800, 600)
            VideoDecoderSurface.attach(103, freshSurface, 800, 600)
            old.close()
            VideoDecoderSurface.detach(103, oldSurface)
            assertEquals(1, attachments)
            assertEquals(0, detachments)
            fresh.close()
            VideoDecoderSurface.attach(103, freshSurface, 800, 600)
            assertEquals(1, attachments)
            assertEquals(1, detachments)
        } finally {
            fresh.close()
        }
    }

    @Test
    fun unknownOwnerCannotBorrowAnotherViewersBinding() {
        var attachments = 0
        val owner = VideoDecoderSurface.register(104, { _, _, _ -> attachments++ }, {})
        try {
            VideoDecoderSurface.attach(999, Any(), 800, 600)
            assertEquals(0, attachments)
            assertFailsWith<IllegalArgumentException> { VideoDecoderSurface.register(0, { _, _, _ -> }, {}) }
        } finally {
            owner.close()
        }
    }
}
