package com.lumina.domain.security

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Covers the engine-backend preference and platform fallback inside [SecretCipher].
 * The existing [SecretCipherTest] exercises the platform AES-GCM path with the
 * backend unregistered; these tests register a stand-in backend to prove the
 * routing and the never-lose-a-credential fallback.
 */
@OptIn(ExperimentalEncodingApi::class)
class SecretCipherBackendTest {
    @AfterTest
    fun clearBackend() {
        // Domain tests must never leak the engine-owned global backend into siblings.
        SecretCipherBackend.seal = null
        SecretCipherBackend.open = null
    }

    @Test
    fun encryptRoutesThroughBackendWhenRegistered() {
        var seenPlaintext: ByteArray? = null
        SecretCipherBackend.seal = { plaintext ->
            seenPlaintext = plaintext
            // Any reversible transform — proves the bytes flow through untouched.
            plaintext.reversedArray()
        }
        val sealed = SecretCipher.encrypt("vnc-secret")
        assertEquals("vnc-secret", seenPlaintext?.decodeToString())
        assertTrue(SecretCipher.isSealed(sealed))
        // Sealed form must not leak the plaintext.
        assertFalse(sealed.contains("vnc-secret"))
    }

    @Test
    fun roundTripsThroughBackend() {
        SecretCipherBackend.seal = { it.reversedArray() }
        SecretCipherBackend.open = { it.reversedArray() }
        val sealed = SecretCipher.encrypt("round-trip")
        assertEquals("round-trip", SecretCipher.decrypt(sealed))
    }

    @Test
    fun backendSealedValueIsNotPlainBase64OfPlaintext() {
        SecretCipherBackend.seal = { it + byteArrayOf(0) }
        val plaintext = "hunter2"
        val sealed = SecretCipher.encrypt(plaintext)
        assertNotEquals(
            SECRET_CIPHER_PREFIX + Base64.encode(plaintext.encodeToByteArray()),
            sealed,
        )
    }

    @Test
    fun decryptFallsBackToPlatformWhenBackendDeclines() {
        // Seal with the built-in platform AEAD while no backend is registered.
        val platformSealed = SecretCipher.encrypt("legacy-platform")
        // Now register a backend that declines (null) — the platform AEAD must still open it.
        SecretCipherBackend.open = { null }
        assertEquals("legacy-platform", SecretCipher.decrypt(platformSealed))
    }

    @Test
    fun decryptFallsBackToPlatformWhenBackendThrows() {
        val platformSealed = SecretCipher.encrypt("legacy-platform-2")
        // A misbehaving/faulting backend must never block credential recovery.
        SecretCipherBackend.open = { error("rust panic") }
        assertEquals("legacy-platform-2", SecretCipher.decrypt(platformSealed))
    }

    @Test
    fun decryptFallsBackToPlatformWhenKeyMismatches() {
        // A backend that "successfully" returns gibberish for an unknown blob still
        // can't accidentally decode a platform-sealed value: a real Rust backend would
        // return null (auth failure) here; we simulate the null path via decline.
        val platformSealed = SecretCipher.encrypt("mismatch")
        SecretCipherBackend.open = { null }
        assertEquals("mismatch", SecretCipher.decrypt(platformSealed))
    }

    @Test
    fun encryptFailsClosedWhenBackendFaults() {
        SecretCipherBackend.seal = { error("engine not ready") }
        assertFailsWith<IllegalStateException> { SecretCipher.encrypt("fallback-seal") }
    }

    @Test
    fun taggedRustRecordsNeverRouteToAnotherCipher() {
        SecretCipherBackend.seal = { it.reversedArray() }
        val sealed = SecretCipher.encrypt("secret")
        assertTrue(sealed.startsWith(SECRET_CIPHER_RUST_PREFIX))
        SecretCipherBackend.open = { error("backend unavailable") }
        assertFailsWith<IllegalStateException> { SecretCipher.decrypt(sealed) }
        SecretCipherBackend.open = null
        assertFailsWith<CredentialCipherUnavailable> { SecretCipher.decrypt(sealed) }
    }

    @Test
    fun legacyRustRecordsPreserveOperationalFailures() {
        val legacy = SECRET_CIPHER_PREFIX + Base64.encode("legacy-rust-password".encodeToByteArray().reversedArray())
        SecretCipherBackend.open = { error("backend temporarily unavailable") }
        assertFailsWith<IllegalStateException> { SecretCipher.decrypt(legacy) }
        SecretCipherBackend.open = null
        assertFailsWith<CredentialCipherUnavailable> { SecretCipher.decrypt(legacy) }
        SecretCipherBackend.open = { it.reversedArray() }
        assertEquals("legacy-rust-password", SecretCipher.decrypt(legacy))
    }

    @Test
    fun taggedPlatformRecordsDoNotCallRustBackend() {
        val sealed = SecretCipher.encrypt("platform")
        assertTrue(sealed.startsWith(SECRET_CIPHER_PLATFORM_PREFIX))
        SecretCipherBackend.open = { error("must not be called") }
        assertEquals("platform", SecretCipher.decrypt(sealed))
        val legacy = SECRET_CIPHER_PREFIX + sealed.removePrefix(SECRET_CIPHER_PLATFORM_PREFIX)
        assertEquals("platform", SecretCipher.decrypt(legacy))
    }

    @Test
    fun decryptRejectsUnsealedValueEvenWithBackendRegistered() {
        SecretCipherBackend.open = { it.reversedArray() }
        assertNull(SecretCipher.decrypt("plain-not-sealed"))
    }
}
