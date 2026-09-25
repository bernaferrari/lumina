package com.lumina.engine.sunshine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class SunshineInputBatchTest {
    @Test fun keyChordIsCopiedAndCannotInterleaveWithPointerInput() = runBlocking {
        val received = MutableStateFlow(emptyList<SunshineInputEvent>())
        val firstKey = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val session = SunshineSession(object : SunshineSessionBackend<String> {
            override suspend fun open(request: SunshineStreamRequest, surface: String) = object : SunshineSessionConnection {
                override suspend fun poll(): SunshineDecodedFrame {
                    delay(5)
                    return SunshineDecodedFrame(100, 100)
                }
                override suspend fun sendInput(event: SunshineInputEvent) {
                    received.update { it + event }
                    if (!firstKey.isCompleted) {
                        firstKey.complete(Unit)
                        release.await()
                    }
                }
                override suspend fun close() = Unit
            }
        })
        try {
            session.attachSurface("fixture")
            session.start(SunshineStreamRequest("host", "identity", "h264"))
            withTimeout(5_000) { while (session.state.value.phase != SunshineStreamPhase.STREAMING) delay(5) }
            val chord = listOf(
                SunshineInputEvent.Key(0xA2, true),
                SunshineInputEvent.Key(0x27, true),
                SunshineInputEvent.Key(0x27, false),
                SunshineInputEvent.Key(0xA2, false),
            )
            val mutable = chord.toMutableList<SunshineInputEvent>()
            session.sendInputs(mutable)
            mutable.clear()
            withTimeout(5_000) { firstKey.await() }
            val move = SunshineInputEvent.MoveRelative(2f, 0f)
            session.sendInput(move)
            release.complete(Unit)
            withTimeout(5_000) { while (received.value.size < 5) delay(5) }
            assertEquals(chord + move, received.value)
        } finally {
            release.complete(Unit)
            session.close()
        }
    }

    @Test fun stoppedSessionNeverReplaysQueuedChordIntoReplacement() = runBlocking {
        val received = MutableStateFlow(emptyList<Pair<String, SunshineInputEvent>>())
        val blocked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val opened = MutableStateFlow(emptyList<String>())
        val session = SunshineSession(object : SunshineSessionBackend<String> {
            override suspend fun open(request: SunshineStreamRequest, surface: String): SunshineSessionConnection {
                opened.update { it + request.host }
                return object : SunshineSessionConnection {
                    override suspend fun poll(): SunshineDecodedFrame {
                        delay(5)
                        return SunshineDecodedFrame(100, 100)
                    }
                    override suspend fun sendInput(event: SunshineInputEvent) {
                        if (request.host == "old") {
                            blocked.complete(Unit)
                            release.await()
                        }
                        received.update { it + (request.host to event) }
                    }
                    override suspend fun close() = Unit
                }
            }
        })
        try {
            session.attachSurface("fixture")
            session.start(SunshineStreamRequest("old", "identity", "h264"))
            withTimeout(5_000) { while (session.state.value.phase != SunshineStreamPhase.STREAMING) delay(5) }
            session.sendInputs(listOf(SunshineInputEvent.Key(0xA2, true), SunshineInputEvent.Key(0xA2, false)))
            withTimeout(5_000) { blocked.await() }
            session.sendInput(SunshineInputEvent.Key(0x0D, true))
            session.start(SunshineStreamRequest("new", "identity", "h264"))
            withTimeout(5_000) {
                while (opened.value.last() != "new" ||
                    session.state.value.phase != SunshineStreamPhase.STREAMING
                ) {
                    delay(5)
                }
            }
            release.complete(Unit)
            val newEvent = SunshineInputEvent.MoveRelative(1f, 1f)
            session.sendInput(newEvent)
            withTimeout(5_000) { while (received.value.none { it.first == "new" }) delay(5) }
            assertEquals(listOf("new" to newEvent), received.value.filter { it.first == "new" })
        } finally {
            release.complete(Unit)
            session.close()
        }
    }
}
