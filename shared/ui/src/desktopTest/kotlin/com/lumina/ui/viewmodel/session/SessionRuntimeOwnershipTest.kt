package com.lumina.ui.viewmodel.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SessionRuntimeOwnershipTest {
    @Test
    fun reusedEngineWaitsForRetirementAndIgnoresOldCancellation() = runTest {
        val disconnectStarted = CompletableDeferred<Unit>()
        val allowDisconnect = CompletableDeferred<Unit>()
        val engine = object : SessionFeatureTestEngine() {
            override suspend fun disconnect(): Result<Unit> {
                disconnectStarted.complete(Unit)
                allowDisconnect.await()
                return Result.success(Unit)
            }
        }
        val runtime = SessionRuntime(backgroundScope, SessionRemoteIo())
        val old = assertNotNull(runtime.claimEngine(engine) { true })
        assertNotNull(runtime.retireEngine(old))
        disconnectStarted.await()

        val nextClaim = async { runtime.claimEngine(engine) { true } }
        runCurrent()
        assertFalse(nextClaim.isCompleted)
        assertNull(runtime.engine)

        allowDisconnect.complete(Unit)
        val next = assertNotNull(nextClaim.await())
        assertNull(runtime.retireEngine(old))
        assertTrue(runtime.ownsEngine(next))
        runtime.retireEngine(next)?.join()
    }

    @Test
    fun closingCannotRestoreForegroundOrReadmitAnEngine() = runTest {
        val runtime = SessionRuntime(backgroundScope, SessionRemoteIo())
        val lease = assertNotNull(runtime.claimEngine(SessionFeatureTestEngine()) { true })
        assertTrue(runtime.seal())
        assertFalse(runtime.seal())
        runtime.sessionBackgrounded = false
        assertNull(runtime.foregroundLease())
        assertFalse(runtime.ownsEngine(lease))
        assertNull(runtime.claimEngine(SessionFeatureTestEngine()) { true })
        runtime.retireEngine(lease)?.join()
    }
}
