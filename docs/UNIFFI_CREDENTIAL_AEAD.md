# Credential AEAD via UniFFI (`remote-88f.1`)

## Status: **implemented**

Stored credentials (VNC/RDP passwords, TURN secrets and similar config values)
are sealed by one audited Rust construction. Every new record names the cipher
that sealed it, so a record can never be opened with the wrong key or algorithm
by accident.

| Layer | Location | Role |
|-------|----------|------|
| Rust AEAD | `rust/lumina-ffi/src/secret.rs` | `secret_seal` / `secret_open` — ChaCha20-Poly1305, random 12-byte nonce, `nonce \|\| ciphertext+tag` |
| UniFFI export | same + generated bindings | JVM/Android/iOS bridge entry points |
| Engine binder | `shared/engine/.../security/SecretCipherBackendBinder.kt` | Registers seal/open with the platform `DeviceKey` |
| Domain seam | `shared/domain/.../security/SecretCipherBackend.kt` | Engine AEAD callback boundary |
| Platform SecretCipher | `SecretCipher.jvm.kt` (desktop + Android), `SecretCipher.ios.kt` | Envelope tags, legacy reads, per-platform fallback policy |
| Fallback key policy | `PlatformCredentialKey.{desktop,android}.kt` | Whether the JVM fallback may seal, and where its key lives |

## Envelope format

A sealed value is `<tag><base64(blob)>`:

| Tag | Sealed by | Blob | Written today |
|-----|-----------|------|---------------|
| `lfc2:chacha20:` | Rust ChaCha20-Poly1305 (`secret_seal`, key = `DeviceKey`) | `nonce(12) \|\| ct+tag(16)` | Yes — every platform once the engine bridge exists |
| `lfc2:aesgcm:` | JVM AES-256-GCM fallback (desktop only) | `iv(12) \|\| ct+tag(16)` | Only on desktop when no Rust backend is registered (domain-only tests/tools) |
| `lfc1:` | Either of the above (pre-tag records) | as above | Never; read-only compatibility |

Decryption rules:

- `lfc2:chacha20:` opens only through the Rust backend. If the backend is not
  registered yet, decryption throws `CredentialCipherUnavailable` (retryable;
  the record is preserved).
- `lfc2:aesgcm:` opens only with the fallback key. A missing key file means the
  record can never authenticate and decrypts to `null`; a platform with no key
  location throws `CredentialCipherUnavailable`.
- `lfc1:` tries the fallback key first (only if its key file already exists),
  then the Rust backend. Authentication decides which one sealed it.
- A tampered blob, wrong key or unprefixed value decrypts to `null`.

## Fallback policy (no silent cipher switch)

`SecretCipher.encrypt` uses the Rust backend whenever it is registered. A
registered backend that throws is a visible failure; it never falls back to
another cipher. Without a registered backend:

| Platform | Behaviour | Fallback key location |
|----------|-----------|-----------------------|
| Desktop (JVM) | Seals with AES-256-GCM, tags `lfc2:aesgcm:` and logs `WARN [SecretCipher] ... sealed with the JVM AES-256-GCM fallback` for every such seal | `~/.lumina/credential.key` (random 32 bytes, mode 0600 where POSIX permissions exist). An empty or relative `user.home` disables the fallback (`CredentialCipherUnavailable`) instead of writing relative to the working directory |
| Android | Fails closed with `CredentialCipherUnavailable`; the Rust cipher always ships with the app | `<app files dir>/credential.key`, used only to read AES-GCM records an older build may have written. Android has no usable `user.home`, which previously resolved to a working-directory-relative path |
| iOS | Fails closed; Keychain-backed `DeviceKey` + Rust AEAD only | none |

A malformed fallback key file is renamed aside (`credential.key.corrupt-<ms>`)
and reported, never silently overwritten.

## Startup wiring

- Desktop: `RustEngineBridge.desktop.kt` → `bindSecretCipherBackend(this::secretSeal, this::secretOpen)`
- Android / iOS: same pattern on bridge init
- `NativeLibraryLoader.ensureLoaded()` and bridge construction run before config
  unseal, so production records are always `lfc2:chacha20:`.

## Tests (keep green)

```bash
./gradlew :shared:domain:desktopTest --tests 'com.lumina.domain.security.SecretCipher*'
./gradlew :shared:engine:desktopTest --tests 'com.lumina.engine.security.SecretCipher*'
cd rust && cargo test -p lumina-ffi secret_
```

`SecretCipherFallbackPolicyTest` pins the tags, the fallback notice, legacy
`lfc1:` reads through either cipher, and the absolute-key-path rule.

## Policy

1. Desktop/Android/iOS bind the Rust backend during `RustEngineBridge` initialization.
2. Device keys are random and protected by platform storage; no deterministic
   PBKDF2 credential key is derived.
3. Plaintext or otherwise unsealed credential values are rejected. Users
   re-enter them instead of paying migration complexity and startup cost.
4. Only desktop retains the JVM AES-GCM fallback, for domain-only execution
   and tests, and announces every fallback seal.

## Non-goals

- Replacing transport E2EE (`lumina-crypto` handshake) — different key schedule
- Rewriting existing `lfc1:` records eagerly (they are re-sealed with a tag the
  next time the credential is saved)
- iOS Keychain / Android Keystore device key derivation changes (`DeviceKey`)
