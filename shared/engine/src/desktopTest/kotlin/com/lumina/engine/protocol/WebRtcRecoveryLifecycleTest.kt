package com.lumina.engine.protocol

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.TransportType
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.engine.rust.RustStreamMetrics
import com.lumina.engine.rust.RustVideoFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Actual WebRTC engine lifecycle with only owned native operations replaced; no relay/media runtime claim. */
class WebRtcRecoveryLifecycleTest {
    @Test
    fun cursorModeIsOwnedByTheCurrentConnectionAndOptionalQueryFailureKeepsItUsable() = fixture {
        backend.presentation = { CursorPresentation.Embedded }
        connect()
        assertEquals(CursorPresentation.Embedded, engine.cursorPresentation)
        engine.disconnect().getOrThrow()
        assertEquals(CursorPresentation.Unspecified, engine.cursorPresentation)
        backend.presentation = { error("older host has no mode query") }
        connect("older-host")
        assertEquals(CursorPresentation.Unspecified, engine.cursorPresentation)
        assertTrue(engine.isConnected)
    }

    @Test
    fun disconnectedModeQueryCannotPublishItsEmbeddedDeclaration() = fixture {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        backend.presentation = {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            CursorPresentation.Embedded
        }
        val pending = scope.launch {
            val caps = Capability(transport = TransportType.WEBRTC)
            engine.connect(
                NegotiatedSession(
                    "held",
                    SessionRole.VIEWER,
                    caps,
                    caps,
                    caps,
                    relayEndpoint = "https://relay.example.test",
                    certPath = "fixture-cert.der",
                ),
            )
        }
        withTimeout(1_500) { entered.await() }
        engine.disconnect().getOrThrow()
        release.complete(Unit)
        withTimeout(1_500) { pending.join() }
        assertEquals(CursorPresentation.Unspecified, engine.cursorPresentation)
        assertFalse(engine.isConnected)
    }

    @Test
    fun unexpectedClosureRetainsOneLossAndInterruptsOnlyCurrentTransfer() = fixture {
        connect()
        val active = FileTransferProgress("owned-upload", 12, 100, state = FileTransferState.Transferring, canCancel = true)
        val callback = backend.fileCallbacks.last()
        callback(listOf(active))
        assertEquals(active, engine.observeFileTransfers().first().single())
        backend.connected = false
        val interrupted = withTimeoutOrNull(1_500) {
            engine.observeFileTransfers().first { it.singleOrNull()?.state == FileTransferState.Interrupted }
        }
        assertNotNull(interrupted, "The actual engine must interrupt its transfer after native closure")
        assertFalse(engine.isConnected)
        assertEquals(FileTransferFailure.Disconnected, interrupted.single().error)
        // Subscribe after closure: terminal feedback must survive observer attachment timing.
        observeEvents()
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
        callback(listOf(active.copy(state = FileTransferState.Completed, bytesTransferred = 100)))
        assertEquals(FileTransferState.Interrupted, engine.observeFileTransfers().first().single().state)
        assertNull(nextEvent(350), "One closure cannot create a second recovery request")
    }

    @Test
    fun preConnectBackgroundDoesNotProbeAndRepeatedForegroundResumesOnce() = fixture {
        engine.setAppForeground(false)
        connect()
        observeEvents()
        backend.connected = false
        delay(400)
        assertEquals(0, backend.reads.get(), "Intentional background must perform no connectivity contact")
        assertTrue(engine.isConnected)
        assertNull(nextEvent(100))
        engine.setAppForeground(true)
        engine.setAppForeground(true)
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
        assertFalse(engine.isConnected)
        assertEquals(1, backend.reads.get(), "Duplicate foreground must not create a second probe worker")
        assertNull(nextEvent(350))
    }

    @Test
    fun backgroundDuringHeldProbeRequiresFreshForegroundResult() = fixture {
        backend.heldProbes = true
        connect()
        observeEvents()
        val held = nextProbe()
        engine.setAppForeground(false)
        held.complete(false)
        delay(350)
        assertTrue(engine.isConnected, "A result received in background cannot retire the connection")
        assertNull(nextEvent(100))
        assertEquals(1, backend.reads.get())
        engine.setAppForeground(true)
        engine.setAppForeground(true)
        nextProbe().complete(false)
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
        assertFalse(engine.isConnected)
        assertEquals(2, backend.reads.get())
    }

    @Test
    fun heldOldProbeAndCallbacksCannotRetireReplacementConnection() = fixture {
        backend.heldProbes = true
        connect("old")
        observeEvents()
        val old = nextProbe()
        val oldCallback = backend.fileCallbacks.last()
        connect("replacement")
        old.complete(false)
        val current = nextProbe()
        current.complete(true)
        oldCallback(listOf(FileTransferProgress("retired-upload", 5, 5, state = FileTransferState.Completed)))
        delay(100)
        assertTrue(engine.isConnected)
        assertTrue(engine.observeFileTransfers().first().isEmpty())
        assertNull(nextEvent(100), "A retired native result cannot request recovery for its replacement")
        nextProbe().complete(false)
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
        assertFalse(engine.isConnected)
    }

    @Test
    fun explicitDisconnectInBackgroundCannotBeResurrectedByForeground() = fixture {
        engine.setAppForeground(false)
        connect()
        observeEvents()
        engine.disconnect().getOrThrow()
        backend.connected = false
        engine.setAppForeground(true)
        engine.setAppForeground(true)
        assertNull(nextEvent(600))
        assertFalse(engine.isConnected)
        assertEquals(0, backend.reads.get())
        assertEquals(
            listOf("initialize:viewer", "connect:viewer", "frames", "control", "displays", "stop-audio", "disconnect-webrtc", "close"),
            backend.calls.toList(),
        )
    }

    @Test
    fun healthyNativeConnectionWithoutFramesDoesNotReportLoss() = fixture {
        connect()
        observeEvents()
        assertNull(nextEvent(650), "Lack of frames is not transport closure")
        assertTrue(engine.isConnected)
        assertEquals(1, backend.opens.get())
    }

    @Test
    fun cleanReconnectClearsRetainedLossAndExplicitCloseRemainsSilent() = fixture {
        connect("first")
        backend.connected = false
        val loss = withTimeoutOrNull(1_500) { engine.observeConnectionEvents().firstOrNull() }
        assertEquals(ConnectionEvent.ConnectionLost, loss)
        engine.disconnect().getOrThrow()
        connect("second")
        assertTrue(engine.isConnected)
        assertNull(withTimeoutOrNull(400) { engine.observeConnectionEvents().firstOrNull() }, "The new connection cannot replay old loss")
        engine.disconnect().getOrThrow()
        assertFalse(engine.isConnected)
        assertNull(withTimeoutOrNull(350) { engine.observeConnectionEvents().firstOrNull() })
        assertEquals(2, backend.opens.get())
        assertEquals(2, backend.calls.count { it == "close" })
    }

    private fun fixture(block: suspend Fixture.() -> Unit) = runBlocking {
        val fixture = Fixture()
        try {
            fixture.block()
        } finally {
            // Every held native call is released before teardown, even when baseline assertions fail.
            fixture.backend.releaseAll()
            fixture.engine.disconnect().getOrThrow()
            fixture.scope.cancel()
        }
    }

    private class Fixture {
        val backend = FakeWebRtcSessionBackend()
        val engine = WebRtcProtocolEngine(RustEngineBridge(), backend)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val events = Channel<ConnectionEvent>(Channel.UNLIMITED)

        suspend fun connect(id: String = "viewer") {
            val capabilities = Capability(transport = TransportType.WEBRTC)
            engine.connect(
                NegotiatedSession(
                    sessionId = id,
                    role = SessionRole.VIEWER,
                    hostCapabilities = capabilities,
                    clientCapabilities = capabilities,
                    agreed = capabilities,
                    relayEndpoint = "https://relay.example.test",
                    certPath = "fixture-cert.der",
                ),
            ).getOrThrow()
            assertTrue(engine.isConnected)
        }

        fun observeEvents() {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.observeConnectionEvents().collect { events.send(it) }
            }
        }

        suspend fun nextEvent(timeoutMs: Long = 1_500): ConnectionEvent? = withTimeoutOrNull(timeoutMs) { events.receive() }
        suspend fun nextProbe(): CompletableDeferred<Boolean> = assertNotNull(
            withTimeoutOrNull(1_500) { backend.probes.receive() },
            "The actual engine must consult its owned native connection",
        )
    }

    private class FakeWebRtcSessionBackend : WebRtcSessionBackend {
        var presentation: suspend () -> CursorPresentation = { CursorPresentation.Unspecified }
        override suspend fun cursorPresentation(): CursorPresentation = presentation()

        @Volatile
        var connected = false

        @Volatile
        var heldProbes = false
        val reads = AtomicInteger()
        val opens = AtomicInteger()
        val calls = CopyOnWriteArrayList<String>()
        val fileCallbacks = CopyOnWriteArrayList<(List<FileTransferProgress>) -> Unit>()
        val probes = Channel<CompletableDeferred<Boolean>>(Channel.UNLIMITED)
        private val held = CopyOnWriteArrayList<CompletableDeferred<Boolean>>()

        override fun initialize(session: NegotiatedSession, certPath: String) {
            calls.add("initialize:${session.sessionId}")
        }
        override fun connect(session: NegotiatedSession, certPath: String) {
            calls.add("connect:${session.sessionId}")
            opens.incrementAndGet()
            connected = true
        }
        override fun startFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) {
            calls.add("frames")
        }
        override fun startControlPump(
            clipboardTextCallback: (String) -> Unit,
            clipboardImageCallback: (String, ByteArray) -> Unit,
            fileProgressCallback: (List<FileTransferProgress>) -> Unit,
            collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
            collabParticipantCallback: (String, String, Boolean) -> Unit,
            audioCallback: (Long, Int, Int, ByteArray) -> Unit,
            chatCallback: (String, Boolean, Long) -> Unit,
        ) {
            calls.add("control")
            fileCallbacks.add(fileProgressCallback)
        }
        override fun fetchDisplays(): List<RemoteDisplay> {
            calls.add("displays")
            return emptyList()
        }
        override fun getDisplays(): List<RemoteDisplay> = emptyList()
        override suspend fun isConnected(): Boolean {
            reads.incrementAndGet()
            if (!heldProbes) return connected
            val reply = CompletableDeferred<Boolean>()
            held.add(reply)
            probes.send(reply)
            // Models native work that returns after caller cancellation; the real monitor must recheck ownership.
            return withContext(NonCancellable) { withTimeout(2_000) { reply.await() } }
        }
        override fun stopAudio() {
            calls.add("stop-audio")
        }
        override fun disconnectWebRtc() {
            calls.add("disconnect-webrtc")
            connected = false
        }
        override fun close() {
            calls.add("close")
        }
        fun releaseAll() {
            heldProbes = false
            held.forEach { it.complete(true) }
        }
    }
}
