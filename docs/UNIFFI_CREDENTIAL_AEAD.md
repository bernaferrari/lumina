# Credential AEAD via UniFFI (`remote-88f.1`)

## Status: **implemented** (verify + document; no greenfield rewrite)

The epic asked to consolidate credential AEAD onto Rust (`lumina-crypto` / FFI)
instead of duplicated Kotlin platform crypto. That path already lands as:

| Layer | Location | Role |
|-------|----------|------|
| Rust AEAD | `rust/lumina-ffi/src/secret.rs` | `secret_seal` / `secret_open` — ChaCha20-Poly1305, random nonce, `nonce\|\|ct+tag` |
| UniFFI export | same + generated bindings | JVM/Android/iOS bridge entry points |
| Engine binder | `shared/engine/.../SecretCipherBackendBinder.kt` | Registers seal/open with `DeviceKey` |
| Domain seam | `shared/domain/.../SecretCipherBackend.kt` | Optional callbacks; platform AEAD fallback |
| Platform SecretCipher | `SecretCipher.jvm.kt` / `SecretCipher.ios.kt` | Prefer backend when registered; else platform AES |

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

### Remaining work (small, not a rewrite)

1. **Assert engine bind on desktop main** — if config is read before bridge init, first seal still uses platform AES; ensure `Main.kt` load order is load native → start bridge/Koin → then config. (Current `Main.kt` loads native then Koin — OK if bridge constructs during Koin.)
2. **Migration note** — values sealed with platform AES still decrypt via fallback; new seals after engine up use Rust. Document for support.
3. **Optional:** mark platform AEAD as deprecated in comments only; do **not** remove fallback (offline/tests/legacy rows).
4. Close bead `remote-88f.1` once CI includes the tests above in the default gate (domain+engine desktopTest already in `make test`).

### Non-goals

- Replacing transport E2EE (`lumina-crypto` handshake) — different key schedule
- Removing `SECRET_CIPHER_PREFIX` / `lfc1:` format
- iOS Keychain / Android Keystore device key derivation changes (`DeviceKey`)
