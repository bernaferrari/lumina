package com.lumina.ui.viewmodel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TeardownLaneTest {
    @Test
    fun finishedTeardownLeavesNoJobOnTheParent() = runBlocking {
        val app = SupervisorJob()
        val lane = TeardownLane(app)
        val release = CompletableDeferred<Unit>()
        val ran = mutableListOf<Int>()

        val held = lane.launch { release.await() }
        val quick = List(3) { i -> lane.launch { synchronized(ran) { ran += i } } }
        quick.forEach { it.join() }
        assertTrue(app.children.any(), "Running teardown stays attached until it finishes")

        release.complete(Unit)
        held.join()
        assertEquals(setOf(0, 1, 2), synchronized(ran) { ran.toSet() })
        assertFalse(app.children.any(), "No teardown Job may outlive its work: ${app.children.toList()}")

        // The lane keeps working after earlier work completed (late upload discards).
        lane.launch { synchronized(ran) { ran += 9 } }.join()
        assertTrue(9 in ran)
        assertFalse(app.children.any<Job>())
        app.cancel()
    }
}
