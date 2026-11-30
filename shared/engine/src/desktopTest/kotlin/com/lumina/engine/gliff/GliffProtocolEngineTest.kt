package com.lumina.engine.gliff

import com.lumina.domain.model.Capability
import com.lumina.domain.model.GliffProfile
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.TransportType
import com.lumina.engine.decode.EncodedVideoPacket
import com.lumina.engine.decode.PlatformVideoDecoder
import com.lumina.engine.decode.SurfaceDecoderFactory
import com.lumina.engine.decode.VideoDecoderSurface
import com.lumina.engine.platform.GliffNativeConnection
import com.lumina.engine.platform.GliffNativeEvent
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.rust.RustVideoFrame
import com.lumina.engine.rust.VideoFrameKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GliffProtocolEngineTest {
    private class FakeConnection : GliffNativeConnection {
        val closeCount = AtomicInteger()
        var onPointer: () -> Unit = {}
        var onClose: () -> Unit = {}
        var onPoll: () -> GliffNativeEvent? = { null }

        override fun poll(): GliffNativeEvent? = onPoll()
        override fun key(code: Int, pressed: Boolean) = Unit
        override fun pointer(x: Double, y: Double) = onPointer()
        override fun button(button: Int, pressed: Boolean) = Unit
        override fun scroll(horizontal: Boolean, value: Double) = Unit
        override fun acknowledge(frameId: Long, decodedAtMs: Long) = Unit
        override fun requestKeyframe() = Unit
        override fun clipboardText(text: String) = Unit
        override fun clipboardImage(mime: String, data: ByteArray) = Unit
        override fun close() {
            closeCount.incrementAndGet()
            onClose()
        }
    }

    private fun session(): NegotiatedSession {
        val capabilities = Capability(transport = TransportType.GLIFF)
        return NegotiatedSession(
            sessionId = "gliff-fixture",
            role = SessionRole.VIEWER,
            hostCapabilities = capabilities,
            clientCapabilities = capabilities,
            agreed = capabilities,
            gliff = GliffProfile("host.example", username = "user", hostKeyAlgorithm = "ssh-ed25519", hostKeyFingerprint = "fingerprint"),
            gliffPassword = "password",
        )
    }

    @Test fun sessionGenerationAdvancesAcrossReconnects() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val opened = mutableListOf<FakeConnection>()
            val engine = GliffProtocolEngine(scope) { _, _, _, _ ->
                FakeConnection().also(opened::add)
            }

            assertEquals(0L, engine.sessionGeneration)
            engine.connect(session()).getOrThrow()
            val first = engine.sessionGeneration
            assertTrue(first != 0L)
            assertTrue(engine.isConnected)
            engine.disconnect().getOrThrow()
            engine.connect(session()).getOrThrow()
            val second = engine.sessionGeneration

            assertTrue(second > first, "reconnect must mint a fresh generation: first=$first second=$second")
            assertTrue(engine.isConnected)
            engine.disconnect().getOrThrow()
            assertEquals(2, opened.size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun nonPositiveScaleFallsBackToOne() {
        assertEquals(1.0, normalizedGliffScale(0))
        assertEquals(1.0, normalizedGliffScale(-1000))
        assertEquals(0.5, normalizedGliffScale(500))
    }

    private class OwnedFakeDecoder(
        val id: Long,
        private val asyncFrameCallback: (RustVideoFrame) -> Unit,
    ) : PlatformVideoDecoder {
        val attachments = java.util.Collections.synchronizedList(mutableListOf<Any>())
        var detachCount = 0
        var releaseCount = 0
        private val registration = VideoDecoderSurface.register(
            id,
            { surface, _, _ -> attachments += surface },
            { detachCount++ },
        )

        fun emitAsync(frame: RustVideoFrame) = asyncFrameCallback(frame)

        override fun decode(packet: EncodedVideoPacket): RustVideoFrame? =
            RustVideoFrame(
                width = packet.width,
                height = packet.height,
                timestampUs = packet.timestampUs,
                data = byteArrayOf(),
                stride = 0,
                kind = VideoFrameKind.SurfaceConfiguration,
            )

        override fun release() {
            releaseCount++
            registration.close()
        }
    }

    private fun gliffEvent(kind: String, frameId: Long = 0, keyframe: Boolean = false): GliffNativeEvent = GliffNativeEvent(
        kind = kind,
        width = 64,
        height = 64,
        viewWidth = 64,
        viewHeight = 64,
        scaleMilli = 1000,
        frameId = frameId,
        timestampUs = frameId,
        keyframe = keyframe,
        data = byteArrayOf(1),
        x = 0.0,
        y = 0.0,
        hotX = 0,
        hotY = 0,
        visible = false,
        message = "",
    )

    @Test fun ownedDecoderIdsAreDistinctAcrossEnginesAndSurvivePeerDisconnect() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val decoders = java.util.Collections.synchronizedList(mutableListOf<OwnedFakeDecoder>())
        val decoderFactory: SurfaceDecoderFactory = { _, id, _, callback ->
            OwnedFakeDecoder(id, callback).also { decoders += it }
        }
        val eventsA = java.util.Collections.synchronizedList(mutableListOf(gliffEvent("config"), gliffEvent("frame", frameId = 1, keyframe = true)))
        val eventsB = java.util.Collections.synchronizedList(mutableListOf(gliffEvent("config"), gliffEvent("frame", frameId = 1, keyframe = true)))
        val connectionA = FakeConnection()
        val connectionB = FakeConnection()
        connectionA.onPoll = {
            synchronized(eventsA) { if (eventsA.isEmpty()) null else eventsA.removeAt(0) }
        }
        connectionB.onPoll = {
            synchronized(eventsB) { if (eventsB.isEmpty()) null else eventsB.removeAt(0) }
        }
        val engineA = GliffProtocolEngine(scope, decoderFactory = decoderFactory) { _, _, _, _ -> connectionA }
        val engineB = GliffProtocolEngine(scope, decoderFactory = decoderFactory) { _, _, _, _ -> connectionB }
        try {
            engineA.connect(session()).getOrThrow()
            engineB.connect(session()).getOrThrow()
            assertEquals(engineA.sessionGeneration, engineB.sessionGeneration)

            val frameA = withTimeout(2_000) {
                engineA.observeVideoFrames().first { it.kind == VideoFrameKind.SurfaceConfiguration }
            }
            val frameB = withTimeout(2_000) {
                engineB.observeVideoFrames().first { it.kind == VideoFrameKind.SurfaceConfiguration }
            }
            assertEquals(2, decoders.size)
            val idA = frameA.nativeSessionGeneration
            val idB = frameB.nativeSessionGeneration
            val decoderA = decoders.single { it.id == idA }
            val decoderB = decoders.single { it.id == idB }
            assertTrue(idA > 0 && idB > 0, "owned decoder IDs must be positive: $idA/$idB")
            assertTrue(idA != idB, "distinct engines must not share a surface owner: $idA/$idB")
            assertEquals(idA, frameA.nativeSessionGeneration)
            assertEquals(idB, frameB.nativeSessionGeneration)

            val surfaceA = Any()
            val surfaceB = Any()
            VideoDecoderSurface.attach(idA, surfaceA, 64, 64)
            VideoDecoderSurface.attach(idB, surfaceB, 64, 64)
            assertEquals(listOf(surfaceA), decoderA.attachments)
            assertEquals(listOf(surfaceB), decoderB.attachments)

            engineA.disconnect().getOrThrow()
            assertEquals(0, decoderB.detachCount, "closing engine A detached engine B's surface")
            decoderB.emitAsync(
                RustVideoFrame(64, 64, 22, byteArrayOf(1), 0, nativeSessionGeneration = 999, kind = VideoFrameKind.DecodedPicture),
            )
            val liveB = withTimeout(2_000) {
                engineB.observeVideoFrames().first { it.kind == VideoFrameKind.DecodedPicture }
            }
            assertEquals(idB, liveB.nativeSessionGeneration)

            decoderA.emitAsync(
                RustVideoFrame(64, 64, 33, byteArrayOf(1), 0, nativeSessionGeneration = 999, kind = VideoFrameKind.DecodedPicture),
            )
            val staleA = withTimeoutOrNull(200) {
                engineA.observeVideoFrames().first { it.kind == VideoFrameKind.DecodedPicture }
            }
            assertEquals(null, staleA, "stale decoder callback published after disconnect")
            engineB.disconnect().getOrThrow()
        } finally {
            engineA.disconnect()
            engineB.disconnect()
            scope.cancel()
        }
    }

    @Test fun disconnectWaitsForInFlightInputBeforeClosingConnection() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val connection = FakeConnection()
            val pointerStarted = CountDownLatch(1)
            val releasePointer = CountDownLatch(1)
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())
            connection.onClose = { events += "close" }
            connection.onPointer = {
                events += "pointer-start"
                pointerStarted.countDown()
                releasePointer.await(2, TimeUnit.SECONDS)
                events += "pointer-end"
            }
            val engine = GliffProtocolEngine(scope) { _, _, _, _ -> connection }
            engine.connect(session()).getOrThrow()

            val input = async(Dispatchers.IO) { engine.sendInputEvent(InputEvent.MouseMove(10, 10)) }
            assertTrue(pointerStarted.await(2, TimeUnit.SECONDS), "input did not enter the native call")
            val closing = async(Dispatchers.IO) { engine.disconnect() }
            delay(100)
            assertEquals(0, connection.closeCount.get(), "disconnect closed while input still held the native call")

            releasePointer.countDown()
            withTimeout(2_000) {
                input.await().getOrThrow()
                closing.await().getOrThrow()
            }
            assertEquals(1, connection.closeCount.get())
            assertTrue(
                events.indexOf("close") > events.indexOf("pointer-end"),
                "input must finish before the connection close is allowed: $events",
            )
        } finally {
            scope.cancel()
        }
    }
}
