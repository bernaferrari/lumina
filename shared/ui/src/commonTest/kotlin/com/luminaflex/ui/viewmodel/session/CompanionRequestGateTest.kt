package com.luminaflex.ui.viewmodel.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CompanionRequestGateTest {
    @Test
    fun tapDuringSlowPollRunsOnceBeforeAnotherSnapshot() = runBlocking {
        withTimeout(2_000) {
            val gate = CompanionRequestGate()
            val releasePoll = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val poll = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.refresh {
                    events += "snapshot-start"
                    releasePoll.await()
                    events += "snapshot-complete"
                }
            }
            val tap = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.action { events += "action" }
            }
            repeat(3) { gate.refresh { events += "unwanted-overlapping-snapshot" } }
            assertEquals(listOf("snapshot-start"), events)
            releasePoll.complete(Unit)
            poll.join()
            tap.join()
            gate.refresh { events += "next-snapshot" }
            assertEquals(listOf("snapshot-start", "snapshot-complete", "action", "next-snapshot"), events)
        }
    }

    @Test
    fun cancelledQueuedTapNeverRunsAfterPollCompletes() = runBlocking {
        withTimeout(2_000) {
            val gate = CompanionRequestGate()
            val releasePoll = CompletableDeferred<Unit>()
            var actionCount = 0
            val poll = launch(start = CoroutineStart.UNDISPATCHED) { gate.refresh { releasePoll.await() } }
            val tap = launch(start = CoroutineStart.UNDISPATCHED) { gate.action { actionCount++ } }
            tap.cancelAndJoin()
            releasePoll.complete(Unit)
            poll.join()
            gate.action { actionCount++ }
            assertEquals(1, actionCount)
        }
    }

    @Test
    fun cancelledOrFailedPollReleasesGate() = runBlocking {
        withTimeout(2_000) {
            val gate = CompanionRequestGate()
            val poll = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.refresh { CompletableDeferred<Unit>().await() }
            }
            poll.cancelAndJoin()
            val failure = runCatching { gate.refresh { error("snapshot failed") } }
            assertTrue(failure.isFailure)
            var invoked = false
            gate.action { invoked = true }
            assertTrue(invoked)
        }
    }
}
