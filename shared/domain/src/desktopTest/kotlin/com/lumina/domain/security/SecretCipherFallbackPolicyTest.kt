package com.lumina.domain.security

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The JVM AES-GCM fallback is explicit, tagged, logged and never relative to the working directory. */
@OptIn(ExperimentalEncodingApi::class)
class SecretCipherFallbackPolicyTest {
    private val defaultNotice = SecretCipher.fallbackNotice

    @AfterTest
    fun restore() {
        SecretCipher.fallbackNotice = defaultNotice
        SecretCipherBackend.seal = null
        SecretCipherBackend.open = null
    }

    @Test
    fun keyFileIsAbsoluteOrUnavailable() {
        // Android's empty user.home used to resolve to "./.lumina/credential.key".
        assertNull(desktopCredentialKeyFile(null))
        assertNull(desktopCredentialKeyFile(""))
        assertNull(desktopCredentialKeyFile("  "))
        assertNull(desktopCredentialKeyFile("relative/home"))
        val file = assertNotNull(desktopCredentialKeyFile("/home/someone"))
        assertTrue(file.isAbsolute)
        assertTrue(file.endsWith(".lumina/credential.key"))
    }

    @Test
    fun fallbackSealIsTaggedAndAnnounced() {
        val notices = mutableListOf<String>()
        SecretCipher.fallbackNotice = { notices += it }

        val sealed = SecretCipher.encrypt("fallback-secret")

        assertTrue(sealed.startsWith(SECRET_CIPHER_PLATFORM_PREFIX), sealed)
        assertEquals(1, notices.size)
        assertTrue(notices.single().contains(SECRET_CIPHER_PLATFORM_PREFIX))
        assertEquals("fallback-secret", SecretCipher.decrypt(sealed))
    }

    @Test
    fun rustSealsAreTaggedAndNeverAnnouncedAsFallback() {
        val notices = mutableListOf<String>()
        SecretCipher.fallbackNotice = { notices += it }
        SecretCipherBackend.seal = { it.reversedArray() }
        SecretCipherBackend.open = { it.reversedArray() }

        val sealed = SecretCipher.encrypt("rust-secret")

        assertTrue(sealed.startsWith(SECRET_CIPHER_RUST_PREFIX), sealed)
        assertTrue(notices.isEmpty())
        assertEquals("rust-secret", SecretCipher.decrypt(sealed))
    }

    @Test
    fun legacyUntaggedRecordsOpenWithWhicheverCipherSealedThem() {
        SecretCipher.fallbackNotice = {}
        val aes = SecretCipher.encrypt("old-aes")
        val legacyAes = SECRET_CIPHER_PREFIX + aes.removePrefix(SECRET_CIPHER_PLATFORM_PREFIX)
        val legacyRust = SECRET_CIPHER_PREFIX + Base64.encode("old-rust".encodeToByteArray().reversedArray())
        SecretCipherBackend.open = { it.reversedArray() }

        assertEquals("old-aes", SecretCipher.decrypt(legacyAes))
        assertEquals("old-rust", SecretCipher.decrypt(legacyRust))
    }
}
