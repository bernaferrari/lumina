package com.luminaflex.engine.security

/**
 * Stable, device-bound 32-byte key fed to the Rust `secret_seal` / `secret_open`
 * AEAD. Derived once per platform from a machine fingerprint
 * (PBKDF2-HMAC-SHA256) and cached — the same "deterministic-but-keyed" approach
 * the domain's fallback AEAD uses, so a value sealed on this machine round-trips
 * on the next launch without persisting any key material to disk.
 *
 * Distinct from the domain's fallback key (different salt/label) by design: the
 * two AEADs use different algorithms anyway, and [bindSecretCipherBackend]'s
 * null-on-mismatch contract makes them transparently interoperable on decrypt.
 */
internal expect object DeviceKey {
    /** The cached 32-byte device-bound key. */
    fun get(): ByteArray
}
