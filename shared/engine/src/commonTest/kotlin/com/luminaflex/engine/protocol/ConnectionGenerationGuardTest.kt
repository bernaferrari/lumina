package com.luminaflex.engine.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectionGenerationGuardTest {
    @Test
    fun callbacksCapturedByRetiredConnectionCannotPublishAfterReconnect() {
        val guard = ConnectionGenerationGuard()
        val bridge = FakeCallbackBridge()
        val received = mutableListOf<String>()

        val oldGeneration = guard.begin()
        bridge.capture { value ->
            guard.publishIfCurrent(oldGeneration) { received += value }
        }

        guard.retire()
        val currentGeneration = guard.begin()
        bridge.capture { value ->
            guard.publishIfCurrent(currentGeneration) { received += value }
        }

        bridge.emit(0, "stale callback")
        bridge.emit(1, "current callback")

        assertEquals(listOf("current callback"), received)
        assertFalse(guard.isCurrent(oldGeneration))
        assertTrue(guard.isCurrent(currentGeneration))
    }

    @Test
    fun currentCallbackRemainsPublishableUntilDisconnectRetiresIt() {
        val guard = ConnectionGenerationGuard()
        val bridge = FakeCallbackBridge()
        val received = mutableListOf<String>()
        val generation = guard.begin()

        bridge.capture { value ->
            guard.publishIfCurrent(generation) { received += value }
        }
        bridge.emit(0, "before disconnect")

        guard.retire()
        bridge.emit(0, "after disconnect")

        assertEquals(listOf("before disconnect"), received)
    }

    private class FakeCallbackBridge {
        private val callbacks = mutableListOf<(String) -> Unit>()

        fun capture(callback: (String) -> Unit) {
            callbacks += callback
        }

        fun emit(index: Int, value: String) {
            callbacks[index](value)
        }
    }
}
