# Plan 001: Lock down legacy unauthenticated relay session/host routes

> **Executor instructions**: Follow this plan step by step. Run every
> verification command and confirm the expected result before moving to the
> next step. If anything in the "STOP conditions" section occurs, stop and
> report — do not improvise. When done, update the status row for this plan
> in `advisor-plans/README.md` — unless a reviewer dispatched you and told you they
> maintain the index.
>
> **Drift check (run first)**:
> `git diff --stat cdfb791..HEAD -- rust/lumina-relay/src/routes/session_routes.rs rust/lumina-relay/src/routes/device_routes.rs rust/lumina-relay/src/routes.rs rust/lumina-transport/src/relay.rs shared/connectivity/src/commonMain/kotlin/com/luminaflex/connectivity/relay/RelayClient.kt shared/connectivity/src/commonMain/kotlin/com/luminaflex/connectivity/DefaultConnectivityManager.kt rust/lumina-host-agent/src/main.rs rust/lumina-relay/tests/relay_unit.rs`
> If any in-scope file changed since this plan was written, compare the
> "Current state" excerpts against the live code before proceeding; on a
> mismatch, treat it as a STOP condition.

## Status

- **Priority**: P0
- **Effort**: M
- **Risk**: MED (live clients still call these routes; must migrate before hard-fail)
- **Depends on**: none
- **Category**: security
- **Planned at**: commit `cdfb791`, 2026-07-16

## Why this matters

Three relay HTTP endpoints mint or return session bearer tokens **without authentication**:

1. `POST /v1/sessions` — creates a session token for any `hostId`
2. `GET /v1/sessions/{id}` — returns the live session bearer token to anyone who knows the id
3. `POST /v1/hosts/register` — rate-limited only; upserts a device row with **empty `password_hash`**, clobbering a real device if the id collides

The secure path already exists: `POST /v1/devices/register` (owner token on re-register) and `POST /v1/devices/connect` (password + optional 2FA/SSO). Legacy clients still hit the open routes. On any internet-facing relay this is a session-takeover / device-wipe class bug.

## Current state

### Vulnerable handlers

`rust/lumina-relay/src/routes/session_routes.rs` (approx lines 18–50):

```rust
pub(in crate::routes) async fn create_session(
    State(state): State<AppState>,
    Json(body): Json<CreateSessionRequest>,
) -> impl IntoResponse {
    // NO auth, NO rate limit
    let token = { /* mint or reuse */ };
    // inserts into session_tokens and returns { sessionId, token }
}

pub(in crate::routes) async fn get_session(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> impl IntoResponse {
    // NO auth — returns the bearer token for any known id
    match state.ephemeral.read().session_tokens.get(&id).cloned() {
        Some(token) => (StatusCode::OK, Json(json!({ "sessionId": id, "token": token }))).into_response(),
        None => StatusCode::NOT_FOUND.into_response(),
    }
}
```

`rust/lumina-relay/src/routes/device_routes.rs` (approx lines 23–56):

```rust
pub(in crate::routes) async fn register_host(...) -> impl IntoResponse {
    // rate-limited only
    state.store.upsert_device(&DeviceRecord {
        id: body.host_id.clone(),
        password_hash: String::new(),  // empty — device becomes passwordless / clobbered
        token: uuid::Uuid::new_v4().to_string(),
        // ...
    });
    // returns session token
}
```

Routes registered in `rust/lumina-relay/src/routes.rs`:

- `.route("/v1/hosts/register", post(device_routes::register_host))`
- `.route("/v1/sessions", post(session_routes::create_session))`
- `.route("/v1/sessions/{id}", get(session_routes::get_session))`

### Live callers (must migrate)

| Caller | Path used | File |
|--------|-----------|------|
| Kotlin `KtorRelayClient.connect` | `POST /v1/sessions` | `shared/connectivity/.../relay/RelayClient.kt:51` |
| Kotlin `KtorRelayClient.registerHost` | `POST /v1/hosts/register` | same file `:63` |
| `DefaultConnectivityManager.connectViaRelay` | via `RelayClient.connect` | `DefaultConnectivityManager.kt:165-169` |
| Rust `RelayConnector::connect` | `POST /v1/sessions` | `rust/lumina-transport/src/relay.rs:45` |
| Rust `RelayConnector::register_host` | `POST /v1/hosts/register` | same file `:70` |
| host-agent | `RelayConnector::register_host` | `rust/lumina-host-agent/src/main.rs:305-312` |

### Secure exemplars (copy these patterns)

- Device register/connect: `rust/lumina-relay/src/routes/device_routes.rs` → `register_device`, `connect_device`
- Auth-gated API session create: `rust/lumina-relay/src/routes/api_routes.rs` → `api_create_session` (device bearer token + rate limit + constant_time_eq)
- Kotlin secure client: `shared/connectivity/.../relay/RelayDeviceRegistry.kt` → `registerDevice` / `connectDevice` already hit `/v1/devices/*`
- Tests: `rust/lumina-relay/tests/relay_unit.rs` → `register_and_connect_device` is the structural pattern for HTTP oneshot tests

### Auth helpers already available

- `crate::util::constant_time_eq`
- `crate::util::rate_limited` + `RATE_MAX_CONNECT` / `RATE_MAX_DEFAULT`
- `crate::util::resolve_authed_device`
- `crate::util::validate_session_token`
- `crate::auth::{hash_password, verify_password, generate_password, generate_device_id}`

## Commands you will need

| Purpose | Command | Expected on success |
|---------|---------|---------------------|
| Relay unit + integration tests | `cargo test -p lumina-relay --manifest-path rust/Cargo.toml` | exit 0 |
| Transport crate tests | `cargo test -p lumina-transport --manifest-path rust/Cargo.toml` | exit 0 |
| Host-agent compile | `cargo build -p lumina-host-agent --manifest-path rust/Cargo.toml` | exit 0 |
| Clippy relay+transport | `cargo clippy -p lumina-relay -p lumina-transport -p lumina-host-agent --manifest-path rust/Cargo.toml -- -D warnings` | exit 0 |
| Kotlin connectivity tests | `./gradlew :shared:connectivity:desktopTest --no-daemon` | BUILD SUCCESSFUL |
| Grep legacy open paths | see Done criteria | no unauth callers remain |

## Scope

**In scope** (the only files you should modify):

- `rust/lumina-relay/src/routes/session_routes.rs`
- `rust/lumina-relay/src/routes/device_routes.rs`
- `rust/lumina-relay/src/routes.rs` (only if removing/rewiring routes)
- `rust/lumina-relay/tests/relay_unit.rs` (new regression tests)
- `rust/lumina-transport/src/relay.rs`
- `rust/lumina-host-agent/src/main.rs` (relay registration block only)
- `shared/connectivity/src/commonMain/kotlin/com/luminaflex/connectivity/relay/RelayClient.kt`
- `shared/connectivity/src/commonMain/kotlin/com/luminaflex/connectivity/DefaultConnectivityManager.kt` (only if connectViaRelay signature/flow must change)
- Optional new small test under `shared/connectivity/src/commonTest/...` if you add pure URL/request builders
- `advisor-plans/README.md` status row

**Out of scope** (do NOT touch):

- SSO/OIDC routes, session transfer, WebRTC signaling auth model
- `POST /v1/api/sessions/create` (already auth-gated) — do not weaken it
- Web viewer (`app/web`) unless a grep proves it calls `/v1/sessions` or `/v1/hosts/register` without auth (at plan time web uses `/v1/devices/connect` via `relay.js`)
- Password hashing changes (plan 003)
- SecretCipher / credential vault (plan 006)
- Product docs beyond a one-line comment on the deleted handlers if useful

## Git workflow

- Branch: `advisor/001-relay-auth-lockdown`
- Commit style: imperative prose (repo norm), e.g. `Lock down legacy relay session routes; migrate callers to /v1/devices/*`
- Do NOT push or open a PR unless the operator instructed it.

## Target design

### Server

1. **`GET /v1/sessions/{id}`** — must **never** return a session bearer token to an unauthenticated caller.
   - Preferred: **remove the route** if nothing legitimate needs it after migration.
   - If kept for status: require `resolve_authed_device` or `validate_session_token`, and return **metadata only** (`active`, `deviceId`, `transport`) — **not** `token`.

2. **`POST /v1/sessions`** — either:
   - **Remove** after callers migrate, **or**
   - Reimplement as a thin deprecated wrapper that requires the same credentials as `connect_device` (device password) and delegates to the same session-mint logic — still rate-limited.
   - Preferred for cleanliness: **remove** once Kotlin/Rust callers use `/v1/devices/connect`.

3. **`POST /v1/hosts/register`** — either:
   - **Remove** after host-agent migrates to `/v1/devices/register`, **or**
   - Reimplement to **never** `upsert_device` with empty password over an existing id:
     - If device exists → require owner `token` (constant-time) and only refresh `last_seen` / `public_key` / cert (same spirit as `reregister_device`).
     - If device does not exist → create via the same path as `create_new_device` (random id **or** accept client id only when free) with **hashed password**, return password once.
   - Preferred: migrate host-agent to `/v1/devices/register` and **delete** `register_host`.

### Clients

1. **Kotlin `KtorRelayClient`**
   - `registerHost` → call `POST /v1/devices/register` (body: name, platform, optional hostCertB64). Persist returned `deviceId`, `password`, `token` via existing config/credential pathways used by `RelayDeviceRegistry` if possible. Prefer **delegating to `RelayDeviceRegistry`** instead of duplicating HTTP.
   - `connect` → call `POST /v1/devices/connect` with `deviceId` + **password** (from `CredentialVault` / config). Must not succeed without a password.
   - If `RelayClient` becomes a thin facade over `RelayDeviceRegistry`, update the interface and Koin binding accordingly. Match existing Koin `@Singleton(binds = …)` style.

2. **`DefaultConnectivityManager.connectViaRelay`**
   - Must obtain password (vault or config) before connect. If password is missing, fail with a clear error (do not hit open routes).

3. **Rust `RelayConnector`**
   - `register_host` → `POST /v1/devices/register`, parse `deviceId`/`password`/`token`, return a struct that includes all three (update `RelaySessionResponse` or add `RelayRegisterResponse`).
   - `connect` → `POST /v1/devices/connect` with device id + password.
   - Update `RelayConfig` to carry `password` / `device_token` as needed.

4. **host-agent** (`main.rs` relay block)
   - Stop calling legacy register. On `--relay`, register via devices API, log device id (not password), store password/token for the process lifetime as the agent already would for heartbeats if applicable.
   - If host-agent today only logs the token and does not heartbeat, still must not use empty-password upsert. Prefer full devices/register + heartbeat pattern used elsewhere; if heartbeat is out of scope, at minimum register securely and document that the agent needs a follow-up for pending-session polling.
   - **STOP** if host-agent relay mode is more entangled than the 10-line block at `main.rs:305-312` and a correct migration needs large control-loop changes — report with a minimal secure stub proposal rather than half-migrating.

## Steps

### Step 1: Drift check + map callers

Run the drift-check command in the executor banner. Confirm the three routes and the five caller sites still match "Current state".

**Verify**: `rg -n '/v1/sessions"|"/v1/hosts/register|fn create_session|fn get_session|fn register_host' rust/lumina-relay rust/lumina-transport rust/lumina-host-agent shared/connectivity --glob '!**/*test*' | head -50` → lists the expected sites.

### Step 2: Add failing regression tests (red)

In `rust/lumina-relay/tests/relay_unit.rs`, add tests modeled on `register_and_connect_device`:

1. `unauthenticated_create_session_is_rejected` — `POST /v1/sessions` with `{"hostId":"anything"}` → **401 or 404 or 410** (not 200). No `token` field in body on failure.
2. `unauthenticated_get_session_does_not_leak_token` — first create a real session via `devices/register` + heartbeat + `devices/connect`; then `GET /v1/sessions/{sessionId}` without auth → **401/404/410**, and body must not contain the session token string.
3. `unauthenticated_hosts_register_does_not_clobber_device` — register a real device via `/v1/devices/register`, note `deviceId`+password; then `POST /v1/hosts/register` with `hostId` equal to that device id; assert either rejected **or** device password still verifies with the original password (`verify_password`) and connect still works. Must **not** wipe to empty hash.
4. Keep a positive path test: devices register → heartbeat → connect still 200.

Run tests expecting the new ones to **fail** before the fix.

**Verify**: `cargo test -p lumina-relay --manifest-path rust/Cargo.toml -- unauthenticated_ -- --nocapture` → new tests fail for the right reason (got 200 / token present / password wiped).

### Step 3: Migrate Rust `RelayConnector` + host-agent

Update `rust/lumina-transport/src/relay.rs` to the devices API. Update host-agent call site. Keep compile green.

**Verify**:

```bash
cargo test -p lumina-transport --manifest-path rust/Cargo.toml
cargo build -p lumina-host-agent --manifest-path rust/Cargo.toml
```

→ exit 0.

### Step 4: Migrate Kotlin `RelayClient` / connectivity

Point `KtorRelayClient` at devices APIs (or delete methods and route `DefaultConnectivityManager` through `RelayDeviceRegistry`). Ensure password is required for connect.

**Verify**: `./gradlew :shared:connectivity:desktopTest --no-daemon` → BUILD SUCCESSFUL.

### Step 5: Lock down or delete server handlers (green)

Implement the server side of "Target design". Prefer deletion of dead handlers + route entries once callers are gone. If you keep stubs, they must auth-gate and must not return tokens on GET without proof of possession.

**Verify**: `cargo test -p lumina-relay --manifest-path rust/Cargo.toml` → all pass, including the four new cases from Step 2.

### Step 6: Clippy + caller grep

**Verify**:

```bash
cargo clippy -p lumina-relay -p lumina-transport -p lumina-host-agent --manifest-path rust/Cargo.toml -- -D warnings
rg -n '"/v1/sessions"' rust shared app --glob '!**/archive/**' --glob '!**/advisor-plans/**'
rg -n '/v1/hosts/register' rust shared app --glob '!**/archive/**' --glob '!**/advisor-plans/**'
```

- Clippy exit 0.
- Remaining `/v1/sessions` hits should only be **auth-gated** routes (`/history`, `/notes`, `/transfer`, …) or test assertions that unauth fails — not client POSTs to bare `/v1/sessions`.
- `/v1/hosts/register` should only appear in tests asserting rejection, archive scripts, or be fully gone.

### Step 7: Update index

Set plan 001 status to DONE in `advisor-plans/README.md`.

## Test plan

- New tests in `rust/lumina-relay/tests/relay_unit.rs` (names above).
- Pattern: existing `register_and_connect_device` oneshot style (axum `oneshot`, `serde_json::Value`).
- Cases: unauth create rejected; unauth get does not leak token; hosts/register cannot clobber password; happy devices path still works.
- If Kotlin gains request-building helpers, unit-test them under `shared/connectivity/src/commonTest` modeled on `RelayAuthUrlTest.kt`.

## Done criteria

Machine-checkable. ALL must hold:

- [ ] `cargo test -p lumina-relay --manifest-path rust/Cargo.toml` exits 0
- [ ] New unauth regression tests exist and pass
- [ ] `cargo test -p lumina-transport --manifest-path rust/Cargo.toml` exits 0
- [ ] `cargo build -p lumina-host-agent --manifest-path rust/Cargo.toml` exits 0
- [ ] `cargo clippy -p lumina-relay -p lumina-transport -p lumina-host-agent --manifest-path rust/Cargo.toml -- -D warnings` exits 0
- [ ] `./gradlew :shared:connectivity:desktopTest --no-daemon` exits 0
- [ ] No production client still POSTs unauthenticated `/v1/sessions` or `/v1/hosts/register`
- [ ] `GET /v1/sessions/{id}` either gone or never returns `token` without auth
- [ ] No files outside the in-scope list are modified (`git status`)
- [ ] `advisor-plans/README.md` status row updated to DONE

## STOP conditions

Stop and report back (do not improvise) if:

- Drift check shows the handlers were already fixed differently — reconcile, don't double-fix.
- Migrating host-agent requires rewriting the whole relay control loop beyond the registration block.
- Kotlin connect path has no password available anywhere (vault/config) and inventing UX is required — report the missing product decision.
- A step's verification fails twice after a reasonable fix attempt.
- Fix appears to require weakening `connect_device` or `api_create_session` auth.

## Maintenance notes

- Reviewers: confirm **no token in unauth GET responses**; confirm **devices table cannot be wiped to empty password_hash** via any remaining host-register alias.
- Follow-up: remove archive Python relay references if they confuse operators (`scripts/archive/relay/`).
- Any new session-minting route must reuse `connect_device` / `api_create_session` gates — do not reintroduce anonymous mint.
