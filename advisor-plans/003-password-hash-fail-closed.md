# Plan 003: Fail closed on password hashing; constant-time verify

> **Executor instructions**: Follow step by step. Verify each step. Update
> `advisor-plans/README.md` when done. Do not improvise past STOP conditions.
>
> **Drift check**: `git diff --stat cdfb791..HEAD -- rust/lumina-relay/src/auth.rs rust/lumina-relay/tests/relay_unit.rs`

## Status

- **Priority**: P0
- **Effort**: S
- **Risk**: LOW
- **Depends on**: none
- **Category**: security
- **Planned at**: commit `cdfb791`, 2026-07-16

## Why this matters

`hash_password` falls back to storing **`plain${password}`** if scrypt fails, and `verify_password` accepts:

1. `scrypt$…` (intended)
2. `plain$…` with non-constant-time string equality
3. **bare plaintext** equality (`plain == stored`)

Any bug, param failure, or corrupted/migrated row can leave relay device passwords recoverable from the DB and comparable in non-constant time. Tokens elsewhere already use `constant_time_eq` — password verify should match that bar for the scrypt digest compare, and must **reject** plaintext storage formats.

## Current state

`rust/lumina-relay/src/auth.rs`:

```rust
pub fn hash_password(plain: &str) -> String {
    let salt: [u8; 16] = rand::rng().random();
    let params = scrypt::Params::new(14, 8, 1, 32)
        .unwrap_or_else(|_| scrypt::Params::recommended());
    let mut derived = [0u8; 32];
    if scrypt::scrypt(plain.as_bytes(), &salt, &params, &mut derived).is_err() {
        // BAD: stores plaintext
        return format!("plain${}", plain);
    }
    // format!("scrypt${salt_b64}${digest_b64}")
}

pub fn verify_password(plain: &str, stored: &str) -> bool {
    if let Some(rest) = stored.strip_prefix("scrypt$") {
        // ... scrypt verify ...
        return actual == expected; // should be constant_time_eq
    }
    if let Some(rest) = stored.strip_prefix("plain$") {
        return plain == rest; // BAD
    }
    plain == stored // BAD: bare plaintext
}
```

Existing unit test: `password_hash_roundtrip` in `rust/lumina-relay/tests/relay_unit.rs`.

Helper already present: `crate::util::constant_time_eq` (also used by TOTP verify in the same `auth.rs` module).

## Commands you will need

| Purpose | Command | Expected |
|---------|---------|----------|
| Auth/relay tests | `cargo test -p lumina-relay --manifest-path rust/Cargo.toml` | exit 0 |
| Clippy | `cargo clippy -p lumina-relay --manifest-path rust/Cargo.toml -- -D warnings` | exit 0 |

## Scope

**In scope**:

- `rust/lumina-relay/src/auth.rs`
- `rust/lumina-relay/tests/relay_unit.rs` (extend password tests)
- Optionally unit tests inside `auth.rs` `#[cfg(test)]` if you add a module there
- `advisor-plans/README.md` status

**Out of scope**:

- Changing scrypt parameters (N=14,r=8,p=1) unless tests prove them invalid
- Migrating historical `plain$` rows in SQLite with a background job — **reject verify** is enough; if a migration helper is trivial and tested, OK, but not required
- Session token comparison (already CT)
- Plan 001 route auth

## Git workflow

- Branch: `advisor/003-password-hash-fail-closed`
- Commit example: `Fail closed on relay password hashing; reject plaintext verifies`

## Steps

### Step 1: Red tests

Add tests (in `relay_unit.rs` next to `password_hash_roundtrip` or in `auth.rs`):

1. `hash_password_always_scrypt_prefix` — output starts with `scrypt$`, never contains the raw password as a suffix after `plain$`.
2. `verify_rejects_plain_prefix` — `verify_password("secret", "plain$secret") == false`.
3. `verify_rejects_bare_plaintext` — `verify_password("secret", "secret") == false`.
4. Keep `password_hash_roundtrip` (true for correct, false for wrong).

**Verify**: new reject tests fail on current code (they currently return true).

### Step 2: Fix `hash_password`

- On `Params::new` failure: use `scrypt::Params::recommended()` (already partially there) or **panic/return Result** — prefer keep `String` API but **never** emit `plain$`.
- On `scrypt::scrypt` failure: **panic** with a clear message **or** change signature to `Result<String, …>`.  
  **Preferred for minimal blast radius**: `expect` / `unwrap_or_else(|| unreachable!)` only if params are statically valid; better: change to return `Result<String, AuthError>` and update call sites (`create_new_device`, rotate password, etc.) to propagate 500 on failure.
  - If changing to `Result` touches many call sites, using `expect("scrypt params/hash must succeed")` after constructing known-good params is acceptable **only if** params are constants proven valid in a unit test.
- Never format `plain$`.

### Step 3: Fix `verify_password`

- Handle only `scrypt$salt$digest`.
- Decode salt/digest; on any parse error return `false`.
- Run scrypt; compare digests with `crate::util::constant_time_eq`.
- **Delete** `plain$` and bare-plaintext branches.
- Optional: if `stored` is empty, return `false` (connect_device already checks empty hash).

### Step 4: Green + clippy

**Verify**:

```bash
cargo test -p lumina-relay --manifest-path rust/Cargo.toml password_
cargo test -p lumina-relay --manifest-path rust/Cargo.toml
cargo clippy -p lumina-relay --manifest-path rust/Cargo.toml -- -D warnings
```

### Step 5: Grep guard + index

**Verify**: `rg -n 'plain\$|plain == stored' rust/lumina-relay/src/auth.rs` → no plaintext fallback.

Mark DONE in `advisor-plans/README.md`.

## Test plan

- Cases listed in Step 1.
- Pattern: existing `password_hash_roundtrip`.
- Do not log passwords in test output.

## Done criteria

- [ ] `hash_password` never returns `plain$…` or bare password
- [ ] `verify_password` rejects `plain$` and bare plaintext
- [ ] scrypt digest compare uses `constant_time_eq`
- [ ] All lumina-relay tests pass
- [ ] Clippy `-D warnings` clean for lumina-relay
- [ ] Only in-scope files changed
- [ ] README status DONE

## STOP conditions

- Call-site blast radius of `Result`-ifying `hash_password` exceeds relay crate (unexpected) — keep `String` + expect on known params instead; if even that fails, STOP.
- Existing DB fixtures in tests depend on `plain$` — update fixtures to scrypt hashes; if production migration is demanded by product, STOP and report rather than silently accepting plaintext forever.

## Maintenance notes

- Reviewers: confirm no `plain$` left in verify path.
- If argon2 migration is desired later, version the prefix (`scrypt$` / `argon2$`) rather than bare strings.
