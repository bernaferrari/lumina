package com.luminaflex.engine.security

/**
 * Stable, random 32-byte key fed to the Rust `secret_seal` / `secret_open` AEAD.
 * Each platform keeps the key in protected local storage and retains its former
 * PBKDF2 device key only as a read-only migration candidate.
 *
 * Distinct from the domain's fallback key (different salt/label) by design: the
 * two AEADs use different algorithms anyway, and [bindSecretCipherBackend]'s
 * null-on-mismatch contract makes them transparently interoperable on decrypt.
 */
internal expect object DeviceKey {
    /** The cached 32-byte device-bound key. */
    fun get(): ByteArray

    /** Current key first, followed by legacy keys accepted for migration. */
    fun decryptionKeys(): List<ByteArray>
}
