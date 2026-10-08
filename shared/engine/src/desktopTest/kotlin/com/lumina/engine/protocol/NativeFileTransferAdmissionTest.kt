package com.lumina.engine.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Same dispatched suspend boundary used by native QUIC and owned WebRTC file callers; no JNI/host measurement. */
class NativeFileTransferAdmissionTest {
    @Test
    fun preparationCannotAdmitAfterItsCapturedConnectionOwnerRetires() = runBlocking {
        var currentOwner = 7
        val capturedOwner = currentOwner
        val admitted = AtomicInteger()
        val cancelled = AtomicInteger()
        val result = nativeFileTransferAdmission(
            checkAdmission = { check(currentOwner == capturedOwner) },
            prepare = { currentOwner = 8 },
            admit = {
                admitted.incrementAndGet()
                "must-not-admit"
            },
            cancel = { cancelled.incrementAndGet() },
        )
        assertTrue(result.isFailure)
        assertEquals(0, admitted.get())
        assertEquals(0, cancelled.get())
    }

    @Test
    fun heldNativeAdmissionCancelsItsExactLateIdAndNeverReturnsAFailureResult() = runBlocking {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val released = CountDownLatch(1)
            val cancelledId = AtomicReference<String?>()
            val cancelThread = AtomicReference<Long?>()
            val returned = AtomicReference<Result<FileTransferHandle>?>()
            val callerThread = Thread.currentThread().id
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                returned.set(
                    nativeFileTransferAdmission(
                        checkAdmission = {},
                        admit = {
                            entered.complete(Unit)
                            check(released.await(5, TimeUnit.SECONDS))
                            "owned-late-upload"
                        },
                        cancel = { id ->
                            cancelledId.set(id)
                            cancelThread.set(Thread.currentThread().id)
                        },
                    ),
                )
            }
            try {
                entered.await()
                pending.cancel(CancellationException("viewer closed"))
                released.countDown()
                pending.join()
                assertTrue(pending.isCancelled)
                assertNull(returned.get(), "Cancellation must propagate, not become a Result.failure")
                assertEquals("owned-late-upload", cancelledId.get())
                assertNotEquals(callerThread, cancelThread.get(), "Native cancellation must run off the caller thread")
            } finally {
                released.countDown()
                pending.cancel()
            }
        }
    }

    @Test
    fun cancellationWaitsForOwnedCleanupDespiteTheCancelledCaller() = runBlocking {
        withTimeout(5_000) {
            val admitted = CompletableDeferred<Unit>()
            val admissionReturn = CountDownLatch(1)
            val cleanupEntered = CompletableDeferred<String>()
            val cleanupReturn = CountDownLatch(1)
            val cleanupFinished = AtomicInteger()
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                nativeFileTransferAdmission(
                    checkAdmission = {},
                    admit = {
                        admitted.complete(Unit)
                        check(admissionReturn.await(5, TimeUnit.SECONDS))
                        "owned-download"
                    },
                    cancel = { id ->
                        cleanupEntered.complete(id)
                        check(cleanupReturn.await(5, TimeUnit.SECONDS))
                        cleanupFinished.incrementAndGet()
                    },
                )
            }
            try {
                admitted.await()
                pending.cancel()
                admissionReturn.countDown()
                assertEquals("owned-download", cleanupEntered.await())
                assertFalse(pending.isCompleted, "Retirement must not report finished while exact native cleanup is held")
                cleanupReturn.countDown()
                pending.join()
                assertTrue(pending.isCancelled)
                assertEquals(1, cleanupFinished.get())
            } finally {
                admissionReturn.countDown()
                cleanupReturn.countDown()
                pending.cancel()
            }
        }
    }

    @Test
    fun alreadyCancelledContextNeverChecksOrContactsNativeAdmission() = runBlocking {
        val checks = AtomicInteger()
        val admissions = AtomicInteger()
        val cancellations = AtomicInteger()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            nativeFileTransferAdmission(
                checkAdmission = { checks.incrementAndGet() },
                admit = {
                    admissions.incrementAndGet()
                    "must-not-exist"
                },
                cancel = { cancellations.incrementAndGet() },
            )
        }
        pending.join()
        assertTrue(pending.isCancelled)
        assertEquals(0, checks.get())
        assertEquals(0, admissions.get())
        assertEquals(0, cancellations.get())
    }

    @Test
    fun successfulAdmissionReturnsItsOwnedHandleWithoutCancellingIt() = runBlocking {
        val checks = AtomicInteger()
        val cancellations = AtomicInteger()
        val result = nativeFileTransferAdmission(
            checkAdmission = { checks.incrementAndGet() },
            admit = { "native-upload-12" },
            cancel = { cancellations.incrementAndGet() },
        )
        assertEquals(FileTransferHandle("native-upload-12", 0), result.getOrThrow())
        // Initial readiness, after suspend preparation, and immediately inside native IO admission.
        assertEquals(3, checks.get())
        assertEquals(0, cancellations.get())
    }

    @Test
    fun failedNativeAdmissionPreservesTheFailureAndDoesNotCancelAnUnknownId() = runBlocking {
        val failure = IllegalStateException("native admission denied")
        val cancellations = AtomicInteger()
        val result = nativeFileTransferAdmission(
            checkAdmission = {},
            admit = { throw failure },
            cancel = { cancellations.incrementAndGet() },
        )
        val reported = assertIs<IllegalStateException>(result.exceptionOrNull())
        assertEquals(failure.message, reported.message)
        assertTrue(
            generateSequence<Throwable>(reported) {
                it.cause
            }.any { it === failure },
            "Suspend stacktrace recovery must retain the original failure",
        )
        assertEquals(0, cancellations.get())
    }

    @Test
    fun deniedAdmissionNeverContactsNativeOrAttemptsCancellation() = runBlocking {
        val denied = IllegalStateException("disconnected owner")
        val admissions = AtomicInteger()
        val cancellations = AtomicInteger()
        val result = nativeFileTransferAdmission(
            checkAdmission = { throw denied },
            admit = {
                admissions.incrementAndGet()
                "must-not-exist"
            },
            cancel = { cancellations.incrementAndGet() },
        )
        assertSame(denied, result.exceptionOrNull())
        assertEquals(0, admissions.get())
        assertEquals(0, cancellations.get())
    }
}
