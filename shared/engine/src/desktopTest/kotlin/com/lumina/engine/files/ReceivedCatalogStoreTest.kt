package com.lumina.engine.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Actual coroutine/owner lifetime seam. Native catalog authenticity is tested by genuine disk EOF controls. */
class ReceivedCatalogStoreTest {
    private class Source : ReceivedCatalogSource {
        var sink: ((ReceivedCatalogSnapshot) -> Unit)? = null
        val shutdowns = AtomicInteger()
        var onShutdown: () -> Unit = {}
        var value = ReceivedCatalogSnapshot(1uL, listOf(ReceivedCatalogFile("fresh-token", "stable-id", "source.txt", 4)), 0, 0)
        override fun setCallback(callback: (ReceivedCatalogSnapshot) -> Unit) {
            this.sink = callback
            callback(value)
        }
        override fun snapshot() = value
        override fun retryPending() = Unit
        override fun shutdown() {
            onShutdown()
            shutdowns.incrementAndGet()
        }
    }

    @Test
    fun staleRevisionAndRetiredOwnerCallbacksCannotChangeCurrentRecovery() = runBlocking {
        val source = Source()
        val store = ReceivedCatalogStore { source }
        assertTrue(store.recover().isSuccess)
        source.sink!!(source.value.copy(revision = 3uL, pendingCount = 1, retryableCount = 1))
        source.sink!!(source.value.copy(revision = 2uL))
        assertEquals(1, store.recovery.value.retryableCount)
        assertEquals("fresh-token", store.recovery.value.files.single().token)
        assertTrue(store.shutdown().isSuccess)
        source.sink!!(source.value.copy(revision = 4uL))
        assertTrue(store.recovery.value.files.isEmpty())
        assertEquals(1, source.shutdowns.get())
        assertTrue(store.shutdown().isSuccess)
        assertEquals(1, source.shutdowns.get())
    }

    @Test
    fun emptyBootstrapExceptionShowsRetryAndDoesNotBecomeEmptySuccessfulHistory() = runBlocking {
        val attempts = AtomicInteger()
        val source = Source()
        val store = ReceivedCatalogStore {
            if (attempts.incrementAndGet() == 1) throw IllegalStateException("")
            source
        }
        assertTrue(store.recover().isFailure)
        assertFalse(store.recovery.value.loading)
        assertTrue(store.recovery.value.error?.isNotBlank() == true)
        assertTrue(store.recover().isSuccess)
        assertEquals(2, attempts.get())
        assertEquals(null, store.recovery.value.error)
        assertEquals("source.txt", store.recovery.value.files.single().name)
        store.shutdown().getOrThrow()
    }

    @Test
    fun cancelledLateNativeAcquireIsActuallyClosedBeforeCancellationReturns() = runBlocking {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val source = Source()
            val store = ReceivedCatalogStore {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                source
            }
            val pending = async(start = CoroutineStart.UNDISPATCHED) { store.recover() }
            try {
                entered.await()
                pending.cancel(CancellationException("caller retired"))
                release.countDown()
                pending.join()
                assertTrue(pending.isCancelled)
                assertEquals(1, source.shutdowns.get())
                assertTrue(store.recovery.value.files.isEmpty())
                assertFalse(store.recovery.value.loading)
            } finally {
                release.countDown()
                pending.cancel()
                store.shutdown().getOrThrow()
            }
        }
    }

    @Test
    fun shutdownWaitsForActualLateAcquireAndOwnedShutdownWithoutPretendingAbortJoined() = runBlocking {
        withTimeout(5_000) {
            val factoryEntered = CompletableDeferred<Unit>()
            val releaseFactory = CountDownLatch(1)
            val shutdownEntered = CompletableDeferred<Unit>()
            val releaseShutdown = CountDownLatch(1)
            val source = Source().apply {
                onShutdown = {
                    shutdownEntered.complete(Unit)
                    check(releaseShutdown.await(5, TimeUnit.SECONDS))
                }
            }
            val store = ReceivedCatalogStore {
                factoryEntered.complete(Unit)
                check(releaseFactory.await(5, TimeUnit.SECONDS))
                source
            }
            val pending = async(start = CoroutineStart.UNDISPATCHED) { store.recover() }
            factoryEntered.await()
            val closing = async(start = CoroutineStart.UNDISPATCHED) { store.shutdown() }
            try {
                assertFalse(closing.isCompleted)
                releaseFactory.countDown()
                shutdownEntered.await()
                assertFalse(closing.isCompleted)
                releaseShutdown.countDown()
                assertTrue(pending.await().isFailure)
                assertTrue(closing.await().isSuccess)
                assertEquals(1, source.shutdowns.get())
                assertTrue(store.recovery.value.files.isEmpty())
            } finally {
                releaseFactory.countDown()
                releaseShutdown.countDown()
                pending.cancel()
                closing.await()
            }
        }
    }
}
