package com.lumina.engine.rust

import uniffi.lumina_ffi.LuminaEncodedPacket
import uniffi.lumina_ffi.LuminaVideoFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A Kotlin exception escaping a UniFFI callback becomes a Rust panic that kills
 * the native pump. Guarded callbacks must report the failure and keep delivering.
 */
class NativeCallbackGuardTest {
    private class RecordingSink : NativeCallbackFailureSink {
        val failures = mutableListOf<Pair<String, Throwable>>()

        override fun onCallbackFailure(callback: String, error: Throwable) {
            failures += callback to error
        }
    }

    private fun frame(timestampUs: ULong) = LuminaVideoFrame(2u, 1u, timestampUs, ByteArray(8), 8u)

    @Test
    fun throwingFrameConsumerIsReportedAndLaterFramesStillArrive() {
        val sink = RecordingSink()
        val delivered = mutableListOf<RustVideoFrame>()
        val callback = guardedFrameCallback(ownerGeneration = 7, failures = sink) { frame ->
            if (frame.timestampUs == 1L) error("consumer bug")
            delivered += frame
        }

        callback.onFrame(frame(1u))
        callback.onFrame(frame(2u))

        assertEquals(listOf("FrameCallback.onFrame"), sink.failures.map { it.first })
        assertIs<IllegalStateException>(sink.failures.single().second)
        assertEquals(listOf(2L), delivered.map { it.timestampUs })
        assertEquals(7L, delivered.single().nativeSessionGeneration)
    }

    @Test
    fun everyControlCallbackContainsItsConsumerFailure() {
        val sink = RecordingSink()
        val callbacks = GuardedControlCallbacks(
            failures = sink,
            clipboardTextCallback = { error("clipboard") },
            clipboardImageCallback = { _, _ -> error("image") },
            fileProgressCallback = { error("files") },
            collabCursorCallback = { _, _, _, _, _ -> error("cursor") },
            collabParticipantCallback = { _, _, _ -> error("participant") },
            audioCallback = { _, _, _, _ -> throw AssertionError("audio") },
            chatCallback = { _, _, _ -> error("chat") },
        )

        callbacks.clipboard.onClipboard("text")
        callbacks.clipboard.onClipboardImage("image/png", ByteArray(1))
        callbacks.files.onTransfersChanged(emptyList())
        callbacks.collab.onCursor("p", "n", 0f, 0f, true)
        callbacks.collab.onParticipant("p", "n", true)
        callbacks.audio.onAudioFrame(1u, 48_000u, 2u, ByteArray(4))
        callbacks.chat.onChat("hi", true, 1u)

        assertEquals(7, sink.failures.size)
        assertIs<AssertionError>(sink.failures.single { it.first == "AudioCallback.onAudioFrame" }.second)
    }

    @Test
    fun encodedAndMetricsCallbacksAreGuardedAndAFailingSinkIsContained() {
        val throwingSink = NativeCallbackFailureSink { _, _ -> error("logging failed too") }
        val packets = guardedEncodedPacketCallback(throwingSink) { error("decoder bug") }
        // Neither the consumer nor the reporter may throw back into Rust.
        packets.onPacket(LuminaEncodedPacket(1u, 1u, 1u, true, ByteArray(1)))

        val sink = RecordingSink()
        var interrupted = false
        val cursor = guardedCursorCallback(sink) { throw InterruptedException("stop") }
        val thread = Thread {
            cursor.onRemoteCursor(
                uniffi.lumina_ffi.LuminaRemoteCursor(0u, true, 0f, 0f, 1u, 1u, 0u, 0u, ByteArray(4), false),
            )
            interrupted = Thread.currentThread().isInterrupted
        }
        thread.start()
        thread.join()
        assertTrue(interrupted, "an interrupt stays visible to the native thread's owner")
        assertEquals(listOf("CursorCallback.onRemoteCursor"), sink.failures.map { it.first })
    }
}
