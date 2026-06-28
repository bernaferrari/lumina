package com.luminaflex.engine.security

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeviceKeyTest {
    @Test
    fun keyIs32BytesAndStableAcrossCalls() {
        val a = DeviceKey.get()
        val b = DeviceKey.get()
        assertEquals(32, a.size)
        // The Rust AEAD requires exactly 32 bytes; a malformed length would reject every seal.
        assertContentEquals(a, b)
    }

    @Test
    fun keyIsNotAllZero() {
        // Sanity: derivation actually produced key material (not an empty/zero buffer).
        assertTrue(DeviceKey.get().any { it != 0.toByte() })
    }
}
