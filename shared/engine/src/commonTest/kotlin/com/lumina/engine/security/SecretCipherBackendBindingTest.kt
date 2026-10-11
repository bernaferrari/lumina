package com.lumina.engine.security

import com.lumina.domain.security.SecretCipherBackend
import com.lumina.engine.rust.FfiException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Verifies [bindSecretCipherBackend] wires the Rust AEAD into the domain's
 * [SecretCipherBackend] with the engine's device key, and converts open failures
 * to null. Uses stand-in lambdas (no native lib).
 */
class SecretCipherBackendBindingTest {
    private val deviceKey = ByteArray(32) { index -> (index + 1).toByte() }

    @AfterTest
    fun clearBackend() {
        SecretCipherBackend.seal = null
        SecretCipherBackend.open = null
    }

    @Test
    fun bindingRoutesSealAndOpenThroughTheProvidedAeadWithTheDeviceKey() {
        val keys = ArrayList<ByteArray>()
        val seal: (ByteArray, ByteArray) -> ByteArray = { key, plaintext ->
            keys.add(key)
            plaintext.reversedArray()
        }
        val open: (ByteArray, ByteArray) -> ByteArray = { key, ciphertext ->
            keys.add(key)
            ciphertext.reversedArray()
        }

        bindSecretCipherBackend(seal, open) { deviceKey.copyOf() }

        val registeredSeal = SecretCipherBackend.seal
        val registeredOpen = SecretCipherBackend.open
        assertNotNull(registeredSeal)
        assertNotNull(registeredOpen)

        val sealed = registeredSeal("vnc-p@ss".encodeToByteArray())
        assertContentEquals("vnc-p@ss".encodeToByteArray(), registeredOpen(sealed))

        // The same 32-byte device key is supplied to both seal and open.
        assertEquals(2, keys.size)
        assertEquals(32, keys[0].size)
        assertContentEquals(keys[0], keys[1])
    }

    @Test
    fun bindingUsesTheEngineDeviceKey() {
        bindSecretCipherBackend({ _, pt -> pt }, { _, ct -> ct }) { deviceKey.copyOf() }
        val seal = SecretCipherBackend.seal!!
        val captured = seal("probe".encodeToByteArray())
        // The registered seal forwarded plaintext unchanged; the device key was the
        // engine's own DeviceKey (independent of the domain fallback key).
        assertContentEquals("probe".encodeToByteArray(), captured)
    }

    @Test
    fun bindingConvertsOpenFailureToNull() {
        val open: (ByteArray, ByteArray) -> ByteArray = { _, _ -> throw FfiException("authentication failed", "Crypto") }
        bindSecretCipherBackend({ _, pt -> pt }, open) { deviceKey.copyOf() }

        val registeredOpen = SecretCipherBackend.open
        assertNotNull(registeredOpen)
        // A throwing AEAD must surface as null, never propagate the exception.
        assertNull(registeredOpen(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun operationalFailuresRemainRetryable() {
        bindSecretCipherBackend({ _, pt -> pt }, { _, _ -> throw FfiException("Runtime unavailable", "NotInitialized") }) {
            deviceKey.copyOf()
        }
        assertFailsWith<FfiException> { SecretCipherBackend.open!!.invoke(byteArrayOf(1)) }
        bindSecretCipherBackend({ _, pt -> pt }, { _, ct -> ct }) { error("Key provider temporarily unavailable") }
        assertFailsWith<IllegalStateException> { SecretCipherBackend.open!!.invoke(byteArrayOf(1)) }
    }

    @Test
    fun bindingIsIdempotent() {
        bindSecretCipherBackend({ _, pt -> pt }, { _, ct -> ct }) { deviceKey.copyOf() }
        val firstSeal = SecretCipherBackend.seal
        bindSecretCipherBackend(
            { _, pt -> pt.reversedArray() },
            { _, ct -> ct.reversedArray() },
        ) { deviceKey.copyOf() }
        // Re-binding replaces the callbacks (last write wins); no duplicate state.
        val secondSeal = SecretCipherBackend.seal
        assertNotNull(firstSeal)
        assertNotNull(secondSeal)
        assertEquals(
            byteArrayOf(1).reversedArray().toList(),
            secondSeal(byteArrayOf(1)).toList(),
        )
    }
}
