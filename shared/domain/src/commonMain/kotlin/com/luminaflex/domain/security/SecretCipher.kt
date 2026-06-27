package com.luminaflex.domain.security

/**
 * Marker prepended to every value sealed by [SecretCipher]. The colon is outside
 * the Base64 alphabet, so a sealed blob can never be confused with a legacy
 * Base64-encoded credential (which never contains a colon).
 */
internal const val SECRET_CIPHER_PREFIX = "lfc1:"

/**
 * Authenticated encryption (encrypt-then-MAC) for credential blobs persisted at
 * rest (SQLDelight rows and the JSON config file). Wrapping secrets here means a
 * raw disk read can no longer recover VNC/RDP/relay/TURN passwords — only code
 * running on this device, with access to the platform-backed key, can unseal them.
 *
 * Platform actuals back the key with a platform secret store; the on-disk value is
 * always ciphertext carrying [SECRET_CIPHER_PREFIX], which lets callers detect and
 * one-shot migrate legacy Base64 rows/config fields on first read.
 *
 * Sealed values are per-device and never synced across platforms, so each actual
 * is free to use its preferred AEAD construction (AES-GCM on JVM, AES-CBC+HMAC on
 * iOS); the [SECRET_CIPHER_PREFIX] contract is the only thing shared.
 */
internal expect object SecretCipher {
    /** Seals [plaintext], producing a [SECRET_CIPHER_PREFIX]-prefixed ciphertext. */
    fun encrypt(plaintext: String): String

    /**
     * Unseals a value previously produced by [encrypt]. Returns `null` for legacy
     * (un-prefixed) values, tampered ciphertext, or any other failure so callers can
     * fall back to a migration / plaintext path without throwing.
     */
    fun decrypt(ciphertext: String): String?

    /** `true` when [value] carries the [SECRET_CIPHER_PREFIX] (already sealed). */
    fun isSealed(value: String): Boolean
}
