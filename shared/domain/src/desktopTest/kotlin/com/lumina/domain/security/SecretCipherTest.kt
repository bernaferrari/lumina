package com.lumina.domain.security

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class SecretCipherTest {
    @Test
    fun roundTripsPlaintext() {
        val plaintext = "vnc-p@ssw0rd!Turn/123"
        val sealed = SecretCipher.encrypt(plaintext)
        assertEquals(plaintext, SecretCipher.decrypt(sealed))
    }

    @Test
    fun sealedValueCarriesTheCipherPrefix() {
        assertTrue(SecretCipher.isSealed(SecretCipher.encrypt("anything")))
        assertFalse(SecretCipher.isSealed("plain-value"))
    }

    @Test
    fun persistedBytesAreNeitherPlaintextNorMereBase64() {
        val plaintext = "hunter2-secret"
        val sealed = SecretCipher.encrypt(plaintext)
        // Must not leak the plaintext into the sealed form…
        assertFalse(sealed.contains(plaintext))
        // …and must not be a plain Base64 of the plaintext either.
        assertNotEquals(SECRET_CIPHER_PREFIX + Base64.encode(plaintext.encodeToByteArray()), sealed)
    }

    @Test
    fun repeatedEncryptionIsNotDeterministic() {
        // A fresh IV per encryption means two seals of the same value differ.
        assertNotEquals(SecretCipher.encrypt("same"), SecretCipher.encrypt("same"))
    }

    @Test
    fun decryptRejectsLegacyBase64AndTamperedCiphertext() {
        // Legacy Base64 (pre-sealing shape) is not a sealed blob.
        assertNull(SecretCipher.decrypt(Base64.encode("legacy".encodeToByteArray())))

        // A single flipped bit must fail authenticated decryption.
        val sealed = SecretCipher.encrypt("real-secret")
        val payload = sealed.removePrefix(SECRET_CIPHER_PLATFORM_PREFIX)
        val bytes = Base64.decode(payload)
        val mid = bytes.size / 2
        bytes[mid] = (bytes[mid].toInt() xor 0x01).toByte()
        val tampered = SECRET_CIPHER_PLATFORM_PREFIX + Base64.encode(bytes)
        assertNull(SecretCipher.decrypt(tampered))
    }

    @Test
    fun sealedBlobsRoundTripAcrossCallsUsingLocalKey() {
        // After the random-key upgrade, encrypt/decrypt must still be stable for
        // the process lifetime (key loaded once from ~/.lumina/credential.key).
        val a = SecretCipher.encrypt("stable-secret")
        val b = SecretCipher.encrypt("another-secret")
        assertEquals("stable-secret", SecretCipher.decrypt(a))
        assertEquals("another-secret", SecretCipher.decrypt(b))
        assertTrue(a.startsWith(SECRET_CIPHER_PLATFORM_PREFIX))
        assertTrue(b.startsWith(SECRET_CIPHER_PLATFORM_PREFIX))
    }
}
