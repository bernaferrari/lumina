package com.lumina.engine.sunshine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Typed admission from [SunshineSession]: a refused batch (no session, wrong
 * phase, replaced session, empty batch) reports [InputAdmission.Rejected], a
 * saturated queue keeps the FAILED state transition AND reports
 * [InputAdmission.SessionFailed], and the awaited variant tells per-batch
 * delivery truth — full drain, or a known delivered prefix when the native
 * send failed or the session was replaced mid-drain. A generation pins every
 * admitted batch to the backend instance that will carry it.
 */
class SunshineInputAdmissionTest {
    private class FakeConnection(val onSend: suspend (SunshineInputEvent) -> Unit = {}) : SunshineSessionConnection {
        override suspend fun poll(): SunshineDecodedFrame {
            delay(5)
            return SunshineDecodedFrame(100, 100)
        }

        override suspend fun sendInput(event: SunshineInputEvent) = onSend(event)
        override suspend fun close() = Unit
    }

    private fun backend(open: suspend (String) -> FakeConnection): SunshineSessionBackend<String> =
        object : SunshineSessionBackend<String> {
            override suspend fun open(request: SunshineStreamRequest, surface: String) = open(request.host)
        }

    private fun session(connection: FakeConnection) = SunshineSession(backend { connection })

    private fun request(host: String = "host") = SunshineStreamRequest(host, "identity", "h264")

    private suspend fun SunshineSession<String>.awaitStreaming() {
        withTimeout(5_000) { while (state.value.phase != SunshineStreamPhase.STREAMING) delay(5) }
    }

    @Test fun admittedBatchesCarryTheLiveSessionGeneration() = runBlocking {
        val received = MutableStateFlow(emptyList<SunshineInputEvent>())
        val session = session(FakeConnection { received.value += it })
        try {
            session.attachSurface("fixture")
            session.start(request())
            session.awaitStreaming()
            val generation = session.state.value.sessionGeneration
            assertEquals(1L, generation, "generations count from one")

            val admission = session.sendInputs(listOf(SunshineInputEvent.Key(0xA2, true)))
            val awaited = session.sendInputsAwaitingDelivery(
                listOf(SunshineInputEvent.Key(0xA2, false)),
                onlySessionGeneration = generation,
            )

            assertEquals(InputAdmission.Accepted(generation), admission)
            assertEquals(SunshineInputDelivery.Delivered(generation), awaited)
            assertEquals(2, received.value.size)
        } finally {
            session.close()
        }
    }

    @Test fun emptyBatchesAreRejectedWithoutTouchingTheSession() = runBlocking {
        val session = session(FakeConnection())
        try {
            assertEquals(
                InputAdmission.Rejected("The input batch was empty."),
                session.sendInputs(emptyList()),
            )
            assertEquals(
                SunshineInputDelivery.NotAdmitted(InputAdmission.Rejected("The input batch was empty.")),
                session.sendInputsAwaitingDelivery(emptyList(), onlySessionGeneration = null),
            )
            assertEquals(SunshineStreamPhase.IDLE, session.state.value.phase)
        } finally {
            session.close()
        }
    }

    @Test fun batchesWithoutAStreamingSessionAreRejectedInsteadOfPretending() = runBlocking {
        val session = session(FakeConnection())
        try {
            val beforeStart = session.sendInputs(listOf(SunshineInputEvent.Key(0x0D, true)))
            assertTrue(beforeStart is InputAdmission.Rejected, "no session: $beforeStart")
            val beforeStartAwaited = session.sendInputsAwaitingDelivery(
                listOf(SunshineInputEvent.Key(0x0D, true)),
                onlySessionGeneration = null,
            )
            assertTrue(
                beforeStartAwaited is SunshineInputDelivery.NotAdmitted &&
                    beforeStartAwaited.admission is InputAdmission.Rejected,
            )

            session.attachSurface("fixture")
            session.start(request())
            session.awaitStreaming()
            session.stop()
            withTimeout(5_000) { while (session.state.value.phase != SunshineStreamPhase.IDLE) delay(5) }

            val afterStop = session.sendInputs(listOf(SunshineInputEvent.Key(0x0D, true)))
            assertTrue(afterStop is InputAdmission.Rejected, "stopped stream: $afterStop")
            assertTrue(
                afterStop.reason.contains("carrying input") || afterStop.reason.contains("replaced"),
                "the reason names the owner/phase gate: ${afterStop.reason}",
            )
        } finally {
            session.close()
        }
    }

    @Test fun saturatedQueueFailsTheSessionAndReportsSessionFailed() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val session = session(FakeConnection { gate.await() })
        try {
            session.attachSurface("fixture")
            session.start(request())
            session.awaitStreaming()

            var failure: InputAdmission? = null
            var attempts = 0
            while (failure == null) {
                val admission = session.sendInputs(listOf(SunshineInputEvent.Key(0xA2, true)))
                if (admission is InputAdmission.Accepted) {
                    attempts++
                    assertTrue(attempts <= 300, "the bounded queue must saturate")
                } else {
                    failure = admission
                }
            }

            assertEquals(InputAdmission.SessionFailed("Remote input stopped. Reconnect to try again."), failure)
            assertEquals(SunshineStreamPhase.FAILED, session.state.value.phase, "the state transition still happens")
            assertEquals(SunshineSessionDiagnosticCode.INPUT_FAILURE, session.state.value.diagnostic?.code)
            val afterFailure = session.sendInputsAwaitingDelivery(
                listOf(SunshineInputEvent.Key(0x0D, true)),
                onlySessionGeneration = null,
            )
            assertTrue(
                afterFailure is SunshineInputDelivery.NotAdmitted &&
                    (afterFailure.admission is InputAdmission.Rejected || afterFailure.admission is InputAdmission.SessionFailed),
                "a failed session admits nothing: $afterFailure",
            )
        } finally {
            gate.complete(Unit)
            session.close()
        }
    }

    @Test fun midBatchNativeFailureReportsPartialDeliveryAndFailsTheSession() = runBlocking {
        val received = MutableStateFlow(emptyList<SunshineInputEvent>())
        val session = session(
            FakeConnection { event ->
                if (event is SunshineInputEvent.Key && !event.pressed) error("native key-up send failed")
                received.value += event
            },
        )
        try {
            session.attachSurface("fixture")
            session.start(request())
            session.awaitStreaming()
            val generation = session.state.value.sessionGeneration

            val delivery = session.sendInputsAwaitingDelivery(
                listOf(SunshineInputEvent.Key(0xA0, true), SunshineInputEvent.Key(0xA0, false)),
                onlySessionGeneration = generation,
            )

            val partial = delivery as SunshineInputDelivery.PartiallyDelivered
            assertEquals(generation, partial.sessionGeneration)
            assertEquals(1, partial.delivered, "the press prefix is the known-delivered count")
            assertEquals("native key-up send failed", partial.reason)
            assertTrue(partial.error is IllegalStateException)
            assertEquals(listOf<SunshineInputEvent>(SunshineInputEvent.Key(0xA0, true)), received.value)
            withTimeout(5_000) { while (session.state.value.phase != SunshineStreamPhase.FAILED) delay(5) }
            assertEquals(SunshineSessionDiagnosticCode.INPUT_FAILURE, session.state.value.diagnostic?.code)
        } finally {
            session.close()
        }
    }

    @Test fun replacedSessionRefusesBatchesPinnedToTheOriginalGeneration() = runBlocking {
        val received = MutableStateFlow(emptyList<Pair<String, SunshineInputEvent>>())
        val enteredOld = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val session = SunshineSession(
            backend { host ->
                FakeConnection { event ->
                    if (host == "old") {
                        enteredOld.complete(Unit)
                        gate.await()
                    }
                    received.value += (host to event)
                }
            },
        )
        try {
            session.attachSurface("fixture")
            session.start(request("old"))
            session.awaitStreaming()
            val oldGeneration = session.state.value.sessionGeneration

            val blockedBatch = async(start = CoroutineStart.UNDISPATCHED) {
                session.sendInputsAwaitingDelivery(
                    listOf(SunshineInputEvent.Key(0x11, true), SunshineInputEvent.Key(0x1D, true)),
                    onlySessionGeneration = oldGeneration,
                )
            }
            withTimeout(5_000) { enteredOld.await() }

            session.start(request("new"))
            withTimeout(5_000) {
                while (session.state.value.sessionGeneration == oldGeneration ||
                    session.state.value.phase != SunshineStreamPhase.STREAMING
                ) {
                    delay(5)
                }
            }
            val newGeneration = session.state.value.sessionGeneration
            assertTrue(newGeneration != oldGeneration, "a restart allocates a fresh generation")

            val pinned = session.sendInputsAwaitingDelivery(
                listOf(SunshineInputEvent.Key(0x0D, true)),
                onlySessionGeneration = oldGeneration,
            )
            assertTrue(
                pinned is SunshineInputDelivery.NotAdmitted && pinned.admission is InputAdmission.Rejected,
                "the replaced session refuses pinned batches: $pinned",
            )

            gate.complete(Unit)
            val fresh = session.sendInputsAwaitingDelivery(
                listOf(SunshineInputEvent.MoveRelative(1f, 1f)),
                onlySessionGeneration = newGeneration,
            )
            assertEquals(SunshineInputDelivery.Delivered(newGeneration), fresh)

            val blockedOutcome = blockedBatch.await()
            val blockedPartial = blockedOutcome as SunshineInputDelivery.PartiallyDelivered
            assertEquals(
                1,
                blockedPartial.delivered,
                "the one event that reached the old backend before the replacement is the delivered prefix",
            )
            assertEquals(
                listOf(SunshineInputEvent.MoveRelative(1f, 1f)),
                received.value.filter { it.first == "new" }.map { it.second },
                "the pinned batch never leaks into the replacement session",
            )
        } finally {
            gate.complete(Unit)
            session.close()
        }
    }

    @Test fun queuedBatchesAreAbandonedWhenTheSessionIsReplacedMidDrain() = runBlocking {
        val enteredOld = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val session = SunshineSession(
            backend { host ->
                FakeConnection {
                    if (host == "old") {
                        enteredOld.complete(Unit)
                        gate.await()
                    }
                }
            },
        )
        try {
            session.attachSurface("fixture")
            session.start(request("old"))
            session.awaitStreaming()

            val blockedBatch = async(start = CoroutineStart.UNDISPATCHED) {
                session.sendInputsAwaitingDelivery(
                    listOf(SunshineInputEvent.Key(0x11, true), SunshineInputEvent.Key(0x1D, true)),
                    onlySessionGeneration = null,
                )
            }
            withTimeout(5_000) { enteredOld.await() }
            val queuedBatch = async(start = CoroutineStart.UNDISPATCHED) {
                session.sendInputsAwaitingDelivery(listOf(SunshineInputEvent.Key(0x0D, true)), onlySessionGeneration = null)
            }
            delay(100) // the queued batch is accepted and sits behind the blocked one

            session.start(request("new"))
            withTimeout(5_000) {
                while (session.state.value.phase != SunshineStreamPhase.STREAMING ||
                    session.state.value.sessionGeneration == 1L
                ) {
                    delay(5)
                }
            }

            gate.complete(Unit)
            val queuedOutcome = withTimeout(5_000) { queuedBatch.await() }
            val queuedPartial = queuedOutcome as SunshineInputDelivery.PartiallyDelivered
            assertEquals(0, queuedPartial.delivered, "the queued batch never reached any backend")
            assertTrue(
                queuedPartial.reason.contains("replaced or stopped"),
                "the abandonment reason explains the teardown: ${queuedPartial.reason}",
            )
            assertEquals(1, (blockedBatch.await() as SunshineInputDelivery.PartiallyDelivered).delivered)
        } finally {
            gate.complete(Unit)
            session.close()
        }
    }
}
