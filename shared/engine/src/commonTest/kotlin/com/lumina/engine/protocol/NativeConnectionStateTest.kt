package com.lumina.engine.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NativeConnectionStateTest {
    private class Lease(val name: String) {
        var closes = 0
    }

    private fun state(closed: MutableList<String> = mutableListOf()) = NativeConnectionState<Lease, String> { lease ->
        lease.closes++
        closed += lease.name
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    fun racingRetirementAndDisconnectCloseTheLeaseExactlyOnce() = runBlocking {
        repeat(200) {
            val lease = Lease("current")
            val connectionScope = scope()
            val connection = state()
            connection.begin(lease, "assets", connectionScope).release()
            connection.markNativeOpen()
            connection.publishConnected("10.0.0.2:4433")

            val racers = List(8) { index ->
                async(Dispatchers.Default) {
                    if (index % 2 == 0) {
                        connection.retire().release()
                    } else {
                        connection.beginDisconnect().released.release()
                    }
                }
            }
            racers.awaitAll()

            assertEquals(1, lease.closes, "the lease must be closed exactly once")
            assertFalse(connectionScope.isActive, "the connection scope must be cancelled")
            assertFalse(connection.isConnected)
            assertNull(connection.connectedEndpoint)
            assertNull(connection.controlLease)
        }
    }

    @Test
    fun newAttemptReleasesOnlyThePreviousConnection() {
        val closed = mutableListOf<String>()
        val connection = state(closed)
        val oldScope = scope()
        val newScope = scope()
        connection.begin(Lease("old"), "old-assets", oldScope).release()
        connection.publishConnected("old")

        connection.begin(Lease("new"), "new-assets", newScope).release()

        assertEquals(listOf("old"), closed)
        assertFalse(oldScope.isActive)
        assertTrue(newScope.isActive)
        assertFalse(connection.isConnected, "a new attempt starts disconnected")
        assertEquals("new", connection.controlLease?.name)
        assertSame("new-assets", connection.companionAssets)
        connection.beginDisconnect().released.release()
        assertEquals(listOf("old", "new"), closed)
    }

    @Test
    fun retirementKeepsNativeTeardownForDisconnectAndDisconnectIsIdempotent() {
        val closed = mutableListOf<String>()
        val connection = state(closed)
        connection.begin(Lease("only"), "assets", scope()).release()
        connection.markNativeOpen()
        connection.publishConnected("endpoint")

        connection.retire().release()
        assertFalse(connection.isConnected)
        assertNull(connection.companionAssets)
        assertTrue(connection.nativeSessionOpen, "the open native session still needs teardown")

        val first = connection.beginDisconnect()
        first.released.release()
        assertTrue(first.nativeTeardown)
        connection.finishDisconnect()

        val second = connection.beginDisconnect()
        second.released.release()
        assertFalse(second.nativeTeardown)
        assertEquals(listOf("only"), closed)
    }

    @Test
    fun ownedConnectionScopeCancelsThePreviousAttempt() {
        val scopes = OwnedConnectionScope()
        val first = scopes.renew()
        val second = scopes.renew()
        assertFalse(first.isActive)
        assertTrue(second.isActive)
        scopes.cancel()
        assertFalse(second.isActive)
    }
}
