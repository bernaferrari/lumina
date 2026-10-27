package com.lumina.engine.security

import com.lumina.engine.rust.UniffiBridgeCore

/**
 * Registers the Rust credential AEAD as soon as the app has a platform context, rather than when
 * the first [com.lumina.engine.rust.RustEngineBridge] happens to be constructed. Android has no
 * fallback cipher, so a credential written before any bridge existed (a pairing link opened on a
 * cold start, for one) failed with "Credential cipher backend is unavailable". The native library
 * loads on the first seal or open, not here, so startup stays cheap.
 */
internal fun installNativeCredentialCipher() {
    bindSecretCipherBackend(
        seal = { key, plaintext ->
            NativeLibrary.ensureLoaded()
            UniffiBridgeCore.secretSeal(key, plaintext)
        },
        open = { key, ciphertext ->
            NativeLibrary.ensureLoaded()
            UniffiBridgeCore.secretOpen(key, ciphertext)
        },
    )
}

/** One load of liblumina_ffi for every Android caller; repeated calls are free. */
internal object NativeLibrary {
    private val loaded by lazy {
        System.setProperty("jna.nounpack", "true")
        System.loadLibrary("lumina_ffi")
    }

    fun ensureLoaded() = loaded
}
