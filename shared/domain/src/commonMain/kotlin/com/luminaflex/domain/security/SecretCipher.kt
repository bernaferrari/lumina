package com.luminaflex.domain.security

/**
 * Marker prepended to every value sealed by [SecretCipher]. The colon is outside
 * the Base64 alphabet, so malformed or unsealed values are rejected immediately.
 */
internal const val SECRET_CIPHER_PREFIX = "lfc1:"

/**
 * Authenticated encryption (encrypt-then-MAC) for credential blobs persisted at
 * rest (SQLDelight rows and the JSON config file). Wrapping secrets here means a
 * raw disk read can no longer recover VNC/RDP/relay/TURN passwords — only code
 * running on this device, with access to the platform-backed key, can unseal them.
 *
 * Platform actuals back the key with a platform secret store; the on-disk value is
 * always ciphertext carrying [SECRET_CIPHER_PREFIX].
 *
 * Sealed values are per-device and never synced across platforms, so each actual
 * uses authenticated encryption; the [SECRET_CIPHER_PREFIX] contract is the only
 * thing shared.
 */
internal expect object SecretCipher {
    /** Seals [plaintext], producing a [SECRET_CIPHER_PREFIX]-prefixed ciphertext. */
    fun encrypt(plaintext: String): String

    /**
     * Unseals a value previously produced by [encrypt]. Returns `null` for
     * unprefixed values, tampered ciphertext, or any other failure.
     */
    fun decrypt(ciphertext: String): String?

    /** `true` when [value] carries the [SECRET_CIPHER_PREFIX] (already sealed). */
    fun isSealed(value: String): Boolean
}
