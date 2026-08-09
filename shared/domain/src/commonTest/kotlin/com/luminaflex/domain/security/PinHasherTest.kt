package com.luminaflex.domain.security

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PinHasherTest {
    @Test
    fun hashIsStableForSamePin() {
        val hash = PinHasher.hash("1234")
        assertTrue(hash.startsWith("pbkdf2-sha256$"))
        assertTrue(PinHasher.verify("1234", hash))
    }

    @Test
    fun verifyRejectsWrongPin() {
        val hash = PinHasher.hash("1234")
        assertFalse(PinHasher.verify("9999", hash))
    }

    @Test
    fun differentPinsProduceDifferentHashes() {
        assertNotEquals(PinHasher.hash("1234"), PinHasher.hash("5678"))
    }

    @Test
    fun rejectsLegacyHashFormat() {
        assertFalse(PinHasher.verify("1234", "legacy-base64-hash"))
    }
}
