package com.luminaflex.engine.security

/** Stable random 32-byte key fed to the Rust `secret_seal` / `secret_open` AEAD. */
internal expect object DeviceKey {
    /** A defensive copy of the cached device-bound key. */
    fun get(): ByteArray
}
