package com.lumina.engine.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeConnectionLossMonitorTest {
    @Test
    fun explicitNativeCloseEmitsOnceAndRetiresCurrentCallbacks() = fixture {
        val generation = generations.begin()
        monitor.start(generation, scope)
        nextProbe().complete(false)
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
        assertFalse(generations.isCurrent(generation))
        assertFalse(generations.publishIfCurrent(generation) { error("Retired callback published") })
        assertNull(withTimeoutOrNull(600) { probes.receive() })
        assertEquals(1, retirements.value)
    }

    @Test
    fun liveEndpointWithoutAnyFramesDoesNotEmitLoss() = fixture {
        val generation = generations.begin()
        monitor.start(generation, scope)
        repeat(3) { nextProbe().complete(true) }
        assertTrue(generations.isCurrent(generation))
        assertNull(withTimeoutOrNull(100) { monitor.events.first() })
    }

    @Test
    fun backgroundDoesNotPollAndRepeatedForegroundStartsOnlyOneWorker() = fixture {
        val generation = generations.begin()
        monitor.setAppForeground(false)
        monitor.start(generation, scope)
        assertNull(withTimeoutOrNull(600) { probes.receive() })
        monitor.setAppForeground(true)
        monitor.setAppForeground(true)
        val admitted = nextProbe()
        assertNull(withTimeoutOrNull(600) { probes.receive() }, "A held getter must not acquire a duplicate worker")
        admitted.complete(false)
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
        assertEquals(1, retirements.value)
    }

    @Test
    fun backgroundDuringHeldProbeDefersLossUntilFreshForegroundProbe() = fixture {
        val generation = generations.begin()
        monitor.start(generation, scope)
        val admitted = nextProbe()
        monitor.setAppForeground(false)
        admitted.complete(false)
        assertNull(withTimeoutOrNull(600) { monitor.events.first() })
        assertNull(withTimeoutOrNull(100) { probes.receive() })
        assertTrue(generations.isCurrent(generation))
        monitor.setAppForeground(true)
        nextProbe().complete(false)
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
    }

    @Test
    fun explicitRetirementRejectsHeldProbeAndForegroundCannotResurrectIt() = fixture {
        val generation = generations.begin()
        monitor.start(generation, scope)
        val admitted = nextProbe()
        generations.retire()
        monitor.stop()
        admitted.complete(false)
        monitor.setAppForeground(false)
        monitor.setAppForeground(true)
        assertNull(withTimeoutOrNull(600) { probes.receive() })
        assertNull(withTimeoutOrNull(100) { monitor.events.first() })
    }

    @Test
    fun oldHeldProbeCannotRetireNewConnection() = fixture {
        val oldGeneration = generations.begin()
        monitor.start(oldGeneration, scope)
        val oldProbe = nextProbe()
        val currentGeneration = generations.begin()
        monitor.start(currentGeneration, scope)
        oldProbe.complete(false)
        val currentProbe = nextProbe()
        assertTrue(generations.isCurrent(currentGeneration))
        assertNull(withTimeoutOrNull(100) { monitor.events.first() })
        currentProbe.complete(false)
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
        assertFalse(generations.isCurrent(currentGeneration))
        assertEquals(1, retirements.value)
    }

    @Test
    fun closureBeforeObserverAttachesRemainsObservable() = fixture {
        val started = monitor.start(generations.begin(), scope)
        nextProbe().complete(false)
        withTimeout(2_000) { started.join() }
        // Attach only after the actual monitor has retired the session and published feedback.
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
    }

    @Test
    fun newConnectionAndExplicitExitClearRetainedTerminalFeedback() = fixture {
        monitor.start(generations.begin(), scope)
        nextProbe().complete(false)
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
        val replacement = generations.begin()
        monitor.start(replacement, scope)
        val currentProbe = nextProbe()
        assertNull(withTimeoutOrNull(100) { monitor.events.first() })
        currentProbe.complete(false)
        assertEquals(ConnectionEvent.ConnectionLost, nextEvent())
        generations.retire()
        monitor.stop()
        assertNull(withTimeoutOrNull(100) { monitor.events.first() })
    }

    @Test
    fun getterExceptionReportsOwnedFatalFeedbackInsteadOfConnectionLoss() = fixture {
        val generation = generations.begin()
        val cause = IllegalStateException("native getter failed")
        monitor.start(generation, scope)
        nextProbe().completeExceptionally(cause)
        val reported = assertIs<IllegalStateException>(assertIs<ConnectionEvent.UnrecoverableError>(nextEvent()).cause)
        assertEquals(cause.message, reported.message)
        assertTrue(
            generateSequence<Throwable>(reported) {
                it.cause
            }.any { it === cause },
            "Suspend stacktrace recovery must retain the original cause",
        )
        assertFalse(generations.isCurrent(generation))
        assertNull(withTimeoutOrNull(600) { probes.receive() })
    }

    @Test
    fun getterExceptionDuringBackgroundDefersOwnedFatalFeedback() = fixture {
        val generation = generations.begin()
        val cause = IllegalStateException("native getter failed")
        monitor.start(generation, scope)
        val admitted = nextProbe()
        monitor.setAppForeground(false)
        admitted.completeExceptionally(cause)
        assertNull(withTimeoutOrNull(600) { monitor.events.first() })
        assertTrue(generations.isCurrent(generation))
        monitor.setAppForeground(true)
        val reported = assertIs<IllegalStateException>(assertIs<ConnectionEvent.UnrecoverableError>(nextEvent()).cause)
        assertEquals(cause.message, reported.message)
        assertTrue(
            generateSequence<Throwable>(reported) {
                it.cause
            }.any { it === cause },
            "Suspend stacktrace recovery must retain the original cause",
        )
        assertFalse(generations.isCurrent(generation))
    }

    @Test
    fun getterCancellationDoesNotPublishFeedbackOrRetireConnection() = fixture {
        val generation = generations.begin()
        monitor.start(generation, scope)
        nextProbe().completeExceptionally(CancellationException("probe owner retired"))
        assertNull(withTimeoutOrNull(600) { monitor.events.first() })
        assertTrue(generations.isCurrent(generation))
        assertEquals(0, retirements.value)
    }

    @Test
    fun retireIfCurrentCannotRetireReplacementToken() {
        val generations = ConnectionGenerationGuard()
        val old = generations.begin()
        val current = generations.begin()
        var publications = 0
        assertFalse(generations.retireIfCurrent(old) { publications++ })
        assertTrue(generations.isCurrent(current))
        assertTrue(generations.retireIfCurrent(current) { publications++ })
        assertEquals(1, publications)
        assertFalse(generations.isCurrent(current))
    }

    @Test
    fun cancellingTheOwningConnectionScopeStopsPolling() = fixture {
        val generation = generations.begin()
        val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val worker = monitor.start(generation, connectionScope)
        nextProbe().complete(true)
        connectionScope.cancel()
        worker.join()
        assertNull(withTimeoutOrNull(600) { probes.receive() }, "a cancelled connection must not keep polling")
        assertTrue(generations.isCurrent(generation))
        assertEquals(0, retirements.value)
    }

    private fun fixture(block: suspend Fixture.() -> Unit) = runBlocking {
        val fixture = Fixture()
        try {
            fixture.block()
        } finally {
            fixture.generations.retire()
            fixture.monitor.stop()
            fixture.scope.cancel()
        }
    }

    private class Fixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val generations = ConnectionGenerationGuard()
        val probes = Channel<CompletableDeferred<Boolean>>(Channel.UNLIMITED)
        val retirements = MutableStateFlow(0)
        val monitor = NativeConnectionLossMonitor(
            generations = generations,
            readIsConnected = {
                val response = CompletableDeferred<Boolean>()
                probes.send(response)
                response.await()
            },
            onRetired = { retirements.value++ },
        )

        suspend fun nextProbe(): CompletableDeferred<Boolean> = withTimeout(2_000) { probes.receive() }

        suspend fun nextEvent(): ConnectionEvent = withTimeout(2_000) { monitor.events.first() }
    }
}
