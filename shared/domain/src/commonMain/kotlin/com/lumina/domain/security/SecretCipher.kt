package com.lumina.domain.security

/** Read-only marker for records created before cipher-tagged envelopes. */
internal const val SECRET_CIPHER_PREFIX = "lfc1:"
internal const val SECRET_CIPHER_RUST_PREFIX = "lfc2:chacha20:"
internal const val SECRET_CIPHER_PLATFORM_PREFIX = "lfc2:aesgcm:"

/** Initialization failure is distinct from a ciphertext that fails authentication. */
internal class CredentialCipherUnavailable : IllegalStateException("Credential cipher backend is unavailable")

/** Device-bound storage. New records identify their cipher; faults never choose another algorithm. */
internal expect object SecretCipher {
    /** Seals [plaintext] in an authenticated envelope tagged with its cipher. */
    fun encrypt(plaintext: String): String

    /**
     * Unseals a value previously produced by [encrypt]. Returns `null` for
     * unprefixed values or tampered ciphertext. An unavailable backend throws
     * [CredentialCipherUnavailable] so storage can preserve the record and retry.
     */
    fun decrypt(ciphertext: String): String?

    /** `true` for a tagged envelope or a supported old sealed record. */
    fun isSealed(value: String): Boolean
}
