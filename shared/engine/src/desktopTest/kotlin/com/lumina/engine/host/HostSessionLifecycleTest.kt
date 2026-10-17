package com.lumina.engine.host

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class HostSessionLifecycleTest {
    private class Fixture {
        val service = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val process = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val lifecycle = HostSessionLifecycle(service, process, Dispatchers.Default)
        private val events = java.util.Collections.synchronizedList(mutableListOf<String>())

        fun record(event: String) {
            events += event
        }

        fun snapshot(): List<String> = synchronized(events) { events.toList() }
    }

    @Test
    fun destroyDoesNotBlockOnAStartupHoldingTheLockAndTearsDownAfterIt() = runBlocking {
        val fixture = Fixture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.lifecycle.launchStart {
            fixture.record("start")
            entered.complete(Unit)
            // Stands in for blocking native start work that ignores cancellation.
            while (!release.isCompleted) Thread.sleep(1)
            fixture.record("started")
        }
        withTimeout(2_000) { entered.await() }

        val began = TimeSource.Monotonic.markNow()
        val teardown = fixture.lifecycle.destroy { fixture.record("teardown") }
        // Simulates Service.onDestroy on the main thread: it must return at once.
        fixture.service.cancel()
        assertTrue(began.elapsedNow().inWholeMilliseconds < 500, "destroy blocked its caller")
        assertEquals(listOf("start"), fixture.snapshot())

        release.complete(Unit)
        withTimeout(2_000) { teardown.join() }
        assertEquals(listOf("start", "started", "teardown"), fixture.snapshot())
        fixture.process.cancel()
    }

    @Test
    fun queuedStartupIsCancelledAndNeverRunsAfterDestroy() = runBlocking {
        val fixture = Fixture()
        val stopEntered = CompletableDeferred<Unit>()
        val releaseStop = CompletableDeferred<Unit>()
        val stop = fixture.process.launchSerialized(fixture) {
            stopEntered.complete(Unit)
            while (!releaseStop.isCompleted) Thread.sleep(1)
            fixture.record("previous stop")
        }
        withTimeout(2_000) { stopEntered.await() }
        val queued = fixture.lifecycle.launchStart { fixture.record("queued start") }

        val teardown = fixture.lifecycle.destroy { fixture.record("teardown") }
        releaseStop.complete(Unit)
        withTimeout(2_000) {
            stop.join()
            teardown.join()
            queued?.join()
        }

        assertEquals(listOf("previous stop", "teardown"), fixture.snapshot())
        assertNull(fixture.lifecycle.launchStart { fixture.record("late start") }, "no start after destroy")
        assertFalse(fixture.snapshot().contains("late start"))
        fixture.process.cancel()
    }

    @Test
    fun teardownRunsEvenWithoutAnyStartup() = runBlocking {
        val fixture = Fixture()
        withTimeout(2_000) { fixture.lifecycle.destroy { fixture.record("teardown") }.join() }
        assertEquals(listOf("teardown"), fixture.snapshot())
        fixture.process.cancel()
    }

    private fun CoroutineScope.launchSerialized(fixture: Fixture, block: () -> Unit) = launch(Dispatchers.Default) {
        fixture.lifecycle.serialized(block)
    }
}
