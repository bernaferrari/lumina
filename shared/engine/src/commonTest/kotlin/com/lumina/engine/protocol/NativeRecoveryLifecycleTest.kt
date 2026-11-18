package com.lumina.engine.protocol

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.TransportType
import com.lumina.engine.rdp.RdpProtocolEngine
import com.lumina.engine.vnc.VncProtocolEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Exercises the real RDP/VNC pump catch and retry callers, replacing only native operations. */
class NativeRecoveryLifecycleTest {
    @Test
    fun vncBackgroundFailureDoesNotSpendRetryOrContactHost() = backgroundFailure(TransportType.VNC)

    @Test
    fun rdpBackgroundFailureDoesNotSpendRetryOrContactHost() = backgroundFailure(TransportType.RDP)

    @Test
    fun vncBackgroundDuringBackoffDefersNativeContact() = backgroundDuringBackoff(TransportType.VNC)

    @Test
    fun rdpBackgroundDuringBackoffDefersNativeContact() = backgroundDuringBackoff(TransportType.RDP)

    @Test
    fun vncDisconnectAfterFailedOpenRetiresWaitingRecovery() = disconnectAfterFailedOpen(TransportType.VNC)

    @Test
    fun rdpDisconnectAfterFailedOpenRetiresWaitingRecovery() = disconnectAfterFailedOpen(TransportType.RDP)

    @Test
    fun vncReplacementRetiresBackgroundRecovery() = replacement(TransportType.VNC)

    @Test
    fun rdpReplacementRetiresBackgroundRecovery() = replacement(TransportType.RDP)

    @Test
    fun vncForegroundRecoveryStillSucceeds() = foregroundRecovery(TransportType.VNC)

    @Test
    fun rdpForegroundRecoveryStillSucceeds() = foregroundRecovery(TransportType.RDP)

    @Test
    fun vncRetryCancellationIsNotReportedAsFailure() = retryCancellation(TransportType.VNC)

    @Test
    fun rdpRetryCancellationIsNotReportedAsFailure() = retryCancellation(TransportType.RDP)

    @Test
    fun vncInitialConnectPreservesPreConnectEventObserver() = initialObserver(TransportType.VNC)

    @Test
    fun rdpInitialConnectPreservesPreConnectEventObserver() = initialObserver(TransportType.RDP)

    @Test
    fun vncSuccessfulRecoveryPublishesSuccessOnExistingEventStream() = successfulRecoveryFeedback(TransportType.VNC)

    @Test
    fun rdpSuccessfulRecoveryPublishesSuccessOnExistingEventStream() = successfulRecoveryFeedback(TransportType.RDP)

    private fun successfulRecoveryFeedback(transport: TransportType) = fixture(transport) {
        val previousGeneration = engine.sessionGeneration
        failPump()
        assertEquals(1, assertIs<ConnectionEvent.Reconnecting>(nextEvent()).attempt)
        finishRetry(awaitFeedback = false)
        val feedback = withTimeout(1_000) { events.receive() }
        assertEquals(ConnectionEvent.Reconnected, feedback)
        assertFalse(feedback is ConnectionEvent.Reconnecting, "Successful open needs success feedback")
        assertFalse(feedback is ConnectionEvent.UnrecoverableError, "Successful open must not report failure")
        assertTrue(engine.isConnected)
        assertTrue(engine.sessionGeneration > previousGeneration, "An in-place reconnect must retire picker leases")
    }

    private fun initialObserver(transport: TransportType) = fixture(transport, observeBeforeConnect = true) {
        failPump()
        assertEquals(1, assertIs<ConnectionEvent.Reconnecting>(nextEvent()).attempt)
        finishRetry()
    }

    private fun backgroundFailure(transport: TransportType) = fixture(transport) {
        engine.setAppForeground(false)
        failPump()
        assertNull(withTimeoutOrNull(250) { events.receive() }, "Background must not consume a retry")
        assertNull(withTimeoutOrNull(1_200) { backend.opens.receive() }, "Background must not contact the host")
        engine.setAppForeground(true)
        engine.setAppForeground(true)
        assertEquals(1, assertIs<ConnectionEvent.Reconnecting>(nextEvent()).attempt)
        finishRetry()
        assertNull(withTimeoutOrNull(250) { backend.opens.receive() }, "Repeated foreground must not open twice")
    }

    private fun backgroundDuringBackoff(transport: TransportType) = fixture(transport) {
        failPump()
        assertEquals(1, assertIs<ConnectionEvent.Reconnecting>(nextEvent()).attempt)
        engine.setAppForeground(false)
        assertNull(withTimeoutOrNull(1_200) { backend.opens.receive() }, "Backoff completion must recheck visibility")
        engine.setAppForeground(true)
        finishRetry()
        assertNull(withTimeoutOrNull(250) { events.receive() })
    }

    private fun disconnectAfterFailedOpen(transport: TransportType) = fixture(transport) {
        failPump()
        assertIs<ConnectionEvent.Reconnecting>(nextEvent())
        assertEquals(session.sessionId, withTimeout(4_000) { backend.opens.receive() }.sessionId)
        backend.openReplies.send(Result.failure(IllegalStateException("connection refused")))
        withTimeout(4_000) { backend.completedOpens.receive() }
        // The old pump has closed the native session and is waiting to retry again.
        engine.setAppForeground(false)
        assertFalse(engine.isConnected)
        engine.disconnect().getOrThrow()
        withTimeout(1_000) { eventCollector.join() }
        engine.setAppForeground(true)
        assertNull(withTimeoutOrNull(2_200) { backend.opens.receive() }, "Explicit disconnect must retire recovery")
        assertFalse(engine.isConnected)
    }

    private fun replacement(transport: TransportType) = fixture(transport) {
        engine.setAppForeground(false)
        failPump()
        val replacement = session.copy(sessionId = "new-owner")
        backend.openReplies.send(Result.success(Unit))
        engine.connect(replacement).getOrThrow()
        assertEquals(replacement.sessionId, withTimeout(4_000) { backend.opens.receive() }.sessionId)
        withTimeout(4_000) { backend.completedOpens.receive() }
        withTimeout(4_000) { backend.polls.receive() }
        engine.setAppForeground(true)
        assertNull(withTimeoutOrNull(1_200) { backend.opens.receive() }, "A retired pump must not reopen the old session")
        assertTrue(engine.isConnected)
    }

    private fun foregroundRecovery(transport: TransportType) = fixture(transport) {
        failPump()
        assertEquals(1, assertIs<ConnectionEvent.Reconnecting>(nextEvent()).attempt)
        finishRetry()
        assertTrue(engine.isConnected)
        assertNull(withTimeoutOrNull(250) { events.receive() })
    }

    private fun retryCancellation(transport: TransportType) = fixture(transport) {
        failPump()
        assertIs<ConnectionEvent.Reconnecting>(nextEvent())
        withTimeout(4_000) { backend.opens.receive() }
        backend.openReplies.send(Result.failure(CancellationException("owner retired")))
        withTimeout(4_000) { backend.completedOpens.receive() }
        assertNull(withTimeoutOrNull(250) { events.receive() }, "Cancellation must not become retry/fatal feedback")
        assertNull(withTimeoutOrNull(1_200) { backend.opens.receive() })
    }

    private fun fixture(transport: TransportType, observeBeforeConnect: Boolean = false, block: suspend Fixture.() -> Unit) = runBlocking {
        val fixture = Fixture(transport)
        try {
            fixture.start(observeBeforeConnect)
            fixture.block()
        } finally {
            fixture.scope.cancel()
            fixture.engine.disconnect()
        }
    }

    private class Fixture(transport: TransportType) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val backend = NativeBackend()
        val engine: ProtocolEngine = when (transport) {
            TransportType.VNC -> VncProtocolEngine(scope, backend)
            TransportType.RDP -> RdpProtocolEngine(scope, backend)
            else -> error("Unexpected transport")
        }
        val session = Capability(transport = transport).let { capability ->
            NegotiatedSession("original", SessionRole.VIEWER, capability, capability, capability)
        }
        val events = Channel<ConnectionEvent>(Channel.UNLIMITED)
        lateinit var eventCollector: kotlinx.coroutines.Job

        suspend fun start(observeBeforeConnect: Boolean) {
            if (observeBeforeConnect) collectEvents()
            backend.openReplies.send(Result.success(Unit))
            engine.connect(session).getOrThrow()
            assertEquals(session.sessionId, withTimeout(4_000) { backend.opens.receive() }.sessionId)
            withTimeout(4_000) { backend.completedOpens.receive() }
            withTimeout(4_000) { backend.polls.receive() }
            if (!observeBeforeConnect) collectEvents()
        }

        private fun collectEvents() {
            eventCollector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.observeConnectionEvents().collect { events.send(it) }
            }
        }

        suspend fun failPump() {
            backend.failures.send(IllegalStateException("internet interrupted"))
            withTimeout(4_000) { backend.deliveredFailures.receive() }
            withTimeout(4_000) {
                while (engine.isConnected) delay(1)
            }
        }

        suspend fun nextEvent(): ConnectionEvent = withTimeout(4_000) { events.receive() }

        suspend fun finishRetry(awaitFeedback: Boolean = true) {
            assertEquals(session.sessionId, withTimeout(4_000) { backend.opens.receive() }.sessionId)
            backend.openReplies.send(Result.success(Unit))
            withTimeout(4_000) { backend.completedOpens.receive() }
            withTimeout(4_000) { backend.polls.receive() }
            assertTrue(engine.isConnected)
            if (awaitFeedback) assertEquals(ConnectionEvent.Reconnected, nextEvent())
        }
    }

    private class NativeBackend : RemoteDesktopSessionBackend {
        val opens = Channel<NegotiatedSession>(Channel.UNLIMITED)
        val openReplies = Channel<Result<Unit>>(Channel.UNLIMITED)
        val completedOpens = Channel<Unit>(Channel.UNLIMITED)
        val polls = Channel<Unit>(Channel.UNLIMITED)
        val failures = Channel<Throwable>(Channel.UNLIMITED)
        val deliveredFailures = Channel<Unit>(Channel.UNLIMITED)

        override suspend fun open(session: NegotiatedSession) {
            opens.send(session)
            try {
                openReplies.receive().getOrThrow()
            } finally {
                completedOpens.send(Unit)
            }
        }

        override suspend fun poll(): VideoFrame? {
            polls.send(Unit)
            val failure = failures.receive()
            deliveredFailures.send(Unit)
            throw failure
        }

        override suspend fun close() = Unit
    }
}
