package com.lumina.connectivity.di

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DiscoveryMulticastTest {
    @Test
    fun overlappingScansReleaseOnlyTheirOwnLocksEvenOnCancellation() = runBlocking {
        var held = 0
        val acquire = {
            held++
            AutoCloseable { held-- }
        }
        val result = withDiscoveryMulticast(acquire) {
            assertEquals(1, held)
            assertFailsWith<CancellationException> {
                withDiscoveryMulticast(acquire) {
                    assertEquals(2, held)
                    throw CancellationException()
                }
            }
            assertEquals(1, held)
            "found"
        }
        assertEquals(0, held)
        assertEquals("found", result)
    }

    @Test
    fun missingWifiServiceDoesNotPreventDiscovery() = runBlocking {
        assertTrue(withDiscoveryMulticast(acquire = { null }) { true })
    }
}
