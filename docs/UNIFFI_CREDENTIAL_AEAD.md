# Credential AEAD via UniFFI (`remote-88f.1`)

## Status: **implemented** (verify + document; no greenfield rewrite)

The epic asked to consolidate credential AEAD onto Rust (`lumina-crypto` / FFI)
instead of duplicated Kotlin platform crypto. That path already lands as:

| Layer | Location | Role |
|-------|----------|------|
| Rust AEAD | `rust/lumina-ffi/src/secret.rs` | `secret_seal` / `secret_open` — ChaCha20-Poly1305, random nonce, `nonce\|\|ct+tag` |
| UniFFI export | same + generated bindings | JVM/Android/iOS bridge entry points |
| Engine binder | `shared/engine/.../SecretCipherBackendBinder.kt` | Registers seal/open with `DeviceKey` |
| Domain seam | `shared/domain/.../SecretCipherBackend.kt` | Engine AEAD callback boundary |
| Platform SecretCipher | `SecretCipher.jvm.kt` / `SecretCipher.ios.kt` | JVM AES-GCM fallback; iOS requires engine AEAD |

### Startup wiring (already)

- Desktop: `RustEngineBridge.desktop.kt` → `bindSecretCipherBackend(this::secretSeal, this::secretOpen)`
- Android / iOS: same pattern on bridge init
- `NativeLibraryLoader.ensureLoaded()` then Koin/bridge construction must run before config unseal for Rust path to win

### Tests (keep green)

```bash
./gradlew :shared:domain:desktopTest --tests 'com.luminaflex.domain.security.SecretCipher*'
./gradlew :shared:engine:desktopTest --tests 'com.luminaflex.engine.security.SecretCipherBackendBindingTest'
cd rust && cargo test -p lumina-ffi secret_
```

### Current policy

1. Desktop/Android/iOS bind the Rust backend during `RustEngineBridge` initialization.
2. Device keys are random and protected by platform storage; no deterministic
   PBKDF2 credential key is derived.
3. Old, plaintext, or otherwise unsealed credential values are rejected. Users
   re-enter them instead of paying migration complexity and startup cost.
4. JVM retains a random-key AES-GCM fallback for domain-only execution and tests.

### Non-goals

- Replacing transport E2EE (`lumina-crypto` handshake) — different key schedule
- Removing `SECRET_CIPHER_PREFIX` / `lfc1:` format
- iOS Keychain / Android Keystore device key derivation changes (`DeviceKey`)
