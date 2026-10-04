package com.lumina.engine.decode

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue

class VideoDecoderSurfaceConcurrencyTest {
    @Test
    fun platformCallbackDoesNotHoldAnotherViewersRegistryLock() {
        val reachedOtherOwner = CountDownLatch(1)
        val other = VideoDecoderSurface.register(202, { _, _, _ -> reachedOtherOwner.countDown() }, {})
        var worker: Thread? = null
        val owner = VideoDecoderSurface.register(201, { _, _, _ ->
            worker = thread {
                VideoDecoderSurface.attach(202, Any(), 800, 600)
            }
            assertTrue(reachedOtherOwner.await(2, TimeUnit.SECONDS), "A platform callback blocked an unrelated viewer's attachment")
        }, {})
        try {
            VideoDecoderSurface.attach(201, Any(), 800, 600)
        } finally {
            worker?.join(3_000)
            owner.close()
            other.close()
        }
    }
}
