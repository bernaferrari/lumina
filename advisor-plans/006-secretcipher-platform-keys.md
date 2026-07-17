# Plan 006: Platform-backed SecretCipher key material (design + first slice)

> **Executor instructions**: This plan is larger and partly a design spike.
> Complete Phase A (design decision recorded in-repo) before Phase B code.
> If Phase B is too large for one PR, land Phase A + JVM desktop slice and file
> a follow-up bead for Android/iOS. Update `advisor-plans/README.md` when done.
>
> **Drift check**: `git diff --stat cdfb791..HEAD -- shared/domain/src/jvmShared/kotlin/com/luminaflex/domain/security/SecretCipher.jvm.kt shared/domain/src/iosMain/kotlin/com/luminaflex/domain/security/SecretCipher.ios.kt shared/domain/src/commonMain/kotlin/com/luminaflex/domain/security/SecretCipher.kt shared/domain/src/commonMain/kotlin/com/luminaflex/domain/security/SecretCipherBackend.kt shared/domain/src/desktopTest/kotlin/com/luminaflex/domain/security/`

## Status

- **Priority**: P1
- **Effort**: L
- **Risk**: MED (credential unlock failures lock users out if migration is wrong)
- **Depends on**: none (soft: land 001–003 first so security review bandwidth is free)
- **Category**: security
- **Planned at**: commit `cdfb791`, 2026-07-16

## Why this matters

`SecretCipher` seals VNC/RDP/relay passwords at rest with AEAD, but the **key is derived via PBKDF2 from non-secret machine attributes** (OS name, arch, username, home path on JVM; OS version, hostname, process name on iOS) plus a **fixed app salt**. Anyone who obtains the SQLDelight DB and knows/guesses those attributes can re-derive the key and decrypt credentials. Docs (`docs/SECURITY.md`) claim platform-backed keys more strongly than the implementation delivers.

`SecretCipherBackend` already allows the Rust engine to register ChaCha20-Poly1305 seal/open — that improves algorithm consistency but **does not** fix key custody if the Rust side also lacks OS keystore binding.

## Current state

### JVM (`SecretCipher.jvm.kt`)

```kotlin
private fun deriveKey(): SecretKeySpec {
    val fingerprint = buildString {
        append("luminaflex-credential-key/v1")
        append('|').append(System.getProperty("os.name").orEmpty())
        append('|').append(System.getProperty("os.arch").orEmpty())
        append('|').append(System.getProperty("user.name").orEmpty())
        append('|').append(System.getProperty("user.home").orEmpty())
    }
    val salt = "luminaflex.secret.salt.v1".encodeToByteArray()
    val spec = PBEKeySpec(fingerprint.toCharArray(), salt, 210_000, KEY_BITS)
    // PBKDF2 → AES key
}
```

### iOS (`SecretCipher.ios.kt`)

Similar PBKDF2 from `NSProcessInfo` version/host/process + fixed salt; AES-CBC+HMAC.

### Sealed blob format

- Prefix `lfc1:` + Base64 payload (documented in `SecretCipher.kt`).
- Backend path: prefix + Base64(nonce||ct||tag) from Rust.
- JVM platform path: prefix + Base64(iv||gcm(ct+tag)).

### Tests

`shared/domain/src/desktopTest/.../SecretCipherTest.kt` — round-trip, prefix, non-determinism, tamper reject. **Must keep green.**

`CredentialVaultTest.kt` — integration with vault migration from legacy Base64.

## Commands you will need

| Purpose | Command | Expected |
|---------|---------|----------|
| Domain desktop tests | `./gradlew :shared:domain:desktopTest --no-daemon` | BUILD SUCCESSFUL |
| Domain compile | `./gradlew :shared:domain:compileKotlinDesktop --no-daemon` | BUILD SUCCESSFUL |

## Scope

**In scope**:

- Phase A design note: `docs/SECURITY.md` section update **and/or** short `docs/CREDENTIAL_STORAGE.md` (only if SECURITY would become too long — prefer updating SECURITY.md)
- `SecretCipher.jvm.kt` / desktop key path
- Android actual if separate from jvmShared — check tree; Android may share jvmShared
- `SecretCipher.ios.kt` if Phase B includes iOS
- Tests under `shared/domain/src/desktopTest/...`
- Optional: engine registration path only if needed for key custody (prefer OS keystore over “more Rust”)
- `advisor-plans/README.md`

**Out of scope**:

- Changing `lfc1:` prefix contract without a versioned `lfc2:` migration plan
- Rewriting CredentialVault API
- Web localStorage secrets
- Relay server password hashing (plan 003)

## Git workflow

- Branch: `advisor/006-secretcipher-platform-keys`
- Prefer two commits: (1) docs/design, (2) implementation slice

## Phase A — Design (must land first)

Write into `docs/SECURITY.md` (Credential storage section) a precise model:

1. **Threat**: offline DB theft.
2. **Goal**: key material lives in OS secret storage (macOS Keychain, Windows DPAPI/Credential Guard as available, Linux libsecret/keyring when available, Android Keystore, iOS Keychain) so copying `*.db` alone is insufficient.
3. **Migration**: on first read after upgrade, if blob decrypts with legacy PBKDF2 key, re-seal with platform key and rewrite row (same spirit as legacy Base64 → `lfc1:` migration in `CredentialVault`).
4. **Fallback**: if OS keystore unavailable (CI/headless), keep PBKDF2 **but document** it as degraded; never silently weaken production desktop builds.
5. **Non-goal for this plan**: cross-device sync of sealed blobs.

**Verify Phase A**: docs updated; no code required yet for A-only PR — but this combined plan expects B.

## Phase B — Implementation (desktop JVM first)

### Recommended approach (desktop)

1. Introduce internal `CredentialKeyStore` expect/actual:
   - `fun getOrCreateKey(): ByteArray` // 32 bytes
2. **macOS desktop (JVM)**: use Keychain via existing JNA dependency if already used elsewhere; if not, prefer a minimal approach:
   - Store a random 32-byte key in the user config dir with **OS file permissions** as interim **only if** Keychain integration is too large — but then STOP and report that this is still weak vs Keychain.
   - **Preferred**: Java `KeyStore` with OS-backed type where available, or call Security framework through JNA.
3. On `encrypt`: use platform AEAD with key from `CredentialKeyStore` (or Rust backend if registered **and** backend uses the same key custody — do not register a Rust backend that still uses a hardcoded key).
4. On `decrypt`: try current key; if fail, try legacy PBKDF2-derived key; if legacy succeeds, re-encrypt with new key and return plaintext (caller/vault already rewrites on migrate — mirror that).
5. Bump an internal key-version marker if needed without breaking `lfc1:` detection — e.g. keep prefix, rely on AEAD failure to attempt legacy.

### Android

If Android shares `jvmShared`, ensure Android Keystore path is used on Android (`KeyStore.getInstance("AndroidKeyStore")`) rather than desktop PBKDF2. This may require splitting `SecretCipher.android.kt` from jvmShared — allowed if needed.

### iOS

Use Keychain (`SecItemAdd`/`SecItemCopyMatching`) for the 32-byte key; keep AES-CBC+HMAC or move to AES-GCM if easy. Migration from PBKDF2 same as JVM.

### Tests

- Round-trip still works.
- Legacy PBKDF2-sealed value still decrypts **once** and re-seals (add test that builds ciphertext with old derive if you keep old function `internal` for tests).
- Tamper still fails.

**Verify**:

```bash
./gradlew :shared:domain:desktopTest --no-daemon
```

## Steps (ordered)

1. Drift check + read all SecretCipher actuals and CredentialVault migrate path.
2. Phase A docs update.
3. Implement desktop keystore-backed key + legacy decrypt fallback.
4. Extend `SecretCipherTest` / add `SecretCipherMigrationTest`.
5. If Android is separate and in scope for this PR, implement AndroidKeystore; else note follow-up in README.
6. iOS same — if timeboxed, leave iOS on PBKDF2 **only if** docs explicitly mark iOS as degraded; prefer not to leave iOS weaker without saying so.
7. Mark DONE or DONE-partial with follow-ups listed in README.

## Done criteria

- [ ] `docs/SECURITY.md` accurately describes key custody + migration (no overclaim)
- [ ] Desktop JVM no longer uses **only** username/home PBKDF2 as the sole production key source when OS secret API is available
- [ ] Legacy sealed blobs still open (migration path tested)
- [ ] `./gradlew :shared:domain:desktopTest --no-daemon` exits 0
- [ ] No plaintext credentials in logs/tests beyond existing patterns
- [ ] README status updated (DONE or BLOCKED with reason)

## STOP conditions

- Cannot access Keychain/Keystore APIs from KMP without new heavy native deps — stop after Phase A + a written options comparison; do not ship a fake “secure” wrapper that still PBKDF2s public fields while claiming Keychain.
- Migration would brick CI tests that assume pure deterministic PBKDF2 across machines — introduce a test-only hook or in-memory keystore, don’t disable security in prod.
- Scope expands into full engine DI rewrite for SecretCipherBackend — out of scope; STOP.

## Maintenance notes

- Reviewers: attempt decrypt of a vault DB copied to another user account — should fail after this lands.
- Follow-up bead: iOS/Android parity if desktop-only slice lands first.
- Never commit real Keychain dump fixtures.
