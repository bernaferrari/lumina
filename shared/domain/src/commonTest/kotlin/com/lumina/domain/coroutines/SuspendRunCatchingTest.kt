package com.lumina.domain.coroutines

import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SuspendRunCatchingTest {
    private class CustomCancellationException(message: String) : CancellationException(message)

    @Test
    fun returnsSuccessForNormalResult() {
        val result = suspendRunCatching { 42 }
        assertTrue(result.isSuccess)
        assertEquals(42, result.getOrNull())
    }

    @Test
    fun returnsFailureForNormalExceptions() {
        val failure = IllegalStateException("network down")
        val result = suspendRunCatching<Int> { throw failure }
        assertTrue(result.isFailure)
        assertSame(failure, result.exceptionOrNull())
    }

    @Test
    fun rethrowsCancellationException() {
        val cancelled = CancellationException("job cancelled")
        val thrown =
            assertFailsWith<CancellationException> {
                suspendRunCatching { throw cancelled }
            }
        assertSame(cancelled, thrown)
    }

    @Test
    fun rethrowsCancellationExceptionSubclasses() {
        val cancelled = CustomCancellationException("timed out")
        val thrown =
            assertFailsWith<CustomCancellationException> {
                suspendRunCatching { throw cancelled }
            }
        assertSame(cancelled, thrown)
    }

    @Test
    fun receiverOverloadCatchesNormalFailuresAndRethrowsCancellation() {
        val ok = "lumina".suspendRunCatching { length }
        assertEquals(6, ok.getOrNull())

        val failure = IllegalArgumentException("invalid")
        val failed = "lumina".suspendRunCatching<String, Int> { throw failure }
        assertSame(failure, failed.exceptionOrNull())

        val cancelled = CancellationException("receiver cancelled")
        val thrown =
            assertFailsWith<CancellationException> {
                "lumina".suspendRunCatching { throw cancelled }
            }
        assertSame(cancelled, thrown)
    }
}
