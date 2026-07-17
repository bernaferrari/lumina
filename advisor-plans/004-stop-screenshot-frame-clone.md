# Plan 004: Stop cloning full RGBA frames for screenshots

> **Executor instructions**: Follow step by step. Verify each step. Update
> `advisor-plans/README.md` when done.
>
> **Drift check**: `git diff --stat cdfb791..HEAD -- rust/lumina-ffi/src/viewer_pump.rs rust/lumina-ffi/src/engine.rs rust/lumina-ffi/src/control_api.rs rust/lumina-ffi/src/types.rs`

## Status

- **Priority**: P1
- **Effort**: M
- **Risk**: LOW
- **Depends on**: none
- **Category**: perf
- **Planned at**: commit `cdfb791`, 2026-07-16

## Why this matters

Every decoded video frame does `last_frame = Some(frame.clone())` before handing the frame to the UI callback. `LuminaVideoFrame.data` is a full RGBA `Vec<u8>` (~8.3 MiB at 1080p). At 60 fps that is ~500 MiB/s of pure memcpy solely so `capture_screenshot` can later clone again. Screenshots are rare; decode is continuous.

## Current state

`rust/lumina-ffi/src/viewer_pump.rs`:

```rust
let frame = LuminaVideoFrame { /* data: decoded.rgba */ };
// Keep the most recent decoded frame for `capture_screenshot`.
crate::ENGINE.lock().last_frame = Some(frame.clone());
frame_callback.on_frame(frame);
```

`rust/lumina-ffi/src/engine.rs` — `EngineState` has `last_frame: Option<LuminaVideoFrame>`.

`rust/lumina-ffi/src/control_api.rs` — `capture_screenshot` clones `last_frame` then PNG-encodes.

`LuminaVideoFrame` is `#[derive(uniffi::Record, Clone)]` — UniFFI records are owned values; the callback must receive an owned frame. The bug is caching via **clone of the same owned value**, not the callback itself.

### Host-side exemplar for buffer reuse mindset

`rust/lumina-host-agent` capture loop pools packet buffers / uses `encode_into` — do not change host code; just match the “don’t copy full frames without need” discipline.

## Commands you will need

| Purpose | Command | Expected |
|---------|---------|----------|
| FFI / workspace tests touching ffi | `cargo test -p lumina-ffi --manifest-path rust/Cargo.toml` | exit 0 |
| Clippy ffi | `cargo clippy -p lumina-ffi --manifest-path rust/Cargo.toml -- -D warnings` | exit 0 |
| control_api unit tests (screenshot png) | `cargo test -p lumina-ffi --manifest-path rust/Cargo.toml capture_ -- --nocapture` | exit 0 |

## Scope

**In scope**:

- `rust/lumina-ffi/src/viewer_pump.rs`
- `rust/lumina-ffi/src/engine.rs` (type of `last_frame` if needed)
- `rust/lumina-ffi/src/control_api.rs` (screenshot path only)
- `rust/lumina-ffi/src/types.rs` **only if** you must adjust derives — prefer not changing the UniFFI record shape
- Tests adjacent to `encode_screenshot_png` in `control_api.rs`
- `advisor-plans/README.md`

**Out of scope**:

- Kotlin Compose canvas / frameFlow
- Changing UniFFI API of `capture_screenshot` return type
- Transport packet buffer pooling (separate finding)
- Hardware decode paths that don’t use `viewer_pump`

## Git workflow

- Branch: `advisor/004-screenshot-no-clone`
- Commit example: `Avoid per-frame RGBA clone for screenshot cache`

## Target design

Pick **one** of these (A preferred):

### Option A — move into cache, clone only for callback (still 1 clone)

```rust
let frame = LuminaVideoFrame { data: decoded.rgba, ... };
// Clone once for the callback OR once for the cache — not both from the same owned value twice unnecessarily.
// Best: store in last_frame by clone only if you must move to callback first...

// Preferred pattern:
let screenshot_frame = LuminaVideoFrame { /* fields cloned cheaply except data via Arc */ };
```

Actually with a plain `Vec<u8>`, you cannot give two owners without clone or Arc.

**Best practical fix with UniFFI Record constraints:**

1. Change `EngineState.last_frame` to `Option<Arc<LuminaVideoFrame>>` **or** `Option<Arc<Vec<u8>>>` + dimensions — but UniFFI record may not contain Arc.
2. Simpler approach that stays UniFFI-clean:
   - Keep `last_frame: Option<LuminaVideoFrame>`
   - **Do not update last_frame every frame.** Update every N ms (e.g. 500ms) or only when `ENGINE.screenshot_armed` is true.
   - **OR** update last_frame by **moving** a clone only on a throttle.

**Preferred implementation (clear + large win):**

```rust
// Throttle screenshot cache to <= 2 Hz (or 1 Hz).
const SCREENSHOT_CACHE_MIN_INTERVAL_US: u64 = 500_000;
// in state: last_frame_stored_at_us: u64
if packet.timestamp_us.saturating_sub(state.last_frame_stored_at_us) >= SCREENSHOT_CACHE_MIN_INTERVAL_US {
    crate::ENGINE.lock().last_frame = Some(frame.clone());
    state.last_frame_stored_at_us = packet.timestamp_us;
}
frame_callback.on_frame(frame);
```

This cuts memcpy ~30× at 60 fps with no UniFFI breakage. Document that screenshots may be up to 500ms stale.

### Option B — Arc internally (more work)

Store `Arc<[u8]>` in engine for screenshot; build `LuminaVideoFrame` for callback with `Vec` from decode (decode already owns the vec). Still one owner for callback; screenshot path copies only on capture. Requires `last_frame` to not be a full `LuminaVideoFrame` clone each time — store dimensions + `Arc<Vec<u8>>` and rebuild on capture.

**Choose A (throttle) unless Arc is already used nearby.** If you implement B cleanly without UniFFI API break, that is also acceptable and better.

## Steps

### Step 1: Confirm hot path

Read `viewer_pump.rs` and `capture_screenshot`. Confirm clone still present.

### Step 2: Implement throttle or Arc cache

Implement Option A or B. Ensure `capture_screenshot` still works when at least one frame was cached.

If throttling, put interval constant in `viewer_pump.rs` or `engine.rs` with a one-line comment.

### Step 3: Unit test screenshot encoder still works

Existing tests around `encode_screenshot_png` in `control_api.rs` must pass. Add a small test if you extract “should_store_screenshot_frame(now, last) -> bool”.

**Verify**:

```bash
cargo test -p lumina-ffi --manifest-path rust/Cargo.toml
cargo clippy -p lumina-ffi --manifest-path rust/Cargo.toml -- -D warnings
```

### Step 4: Grep

**Verify**: `rg -n 'last_frame = Some\(frame\.clone' rust/lumina-ffi` → either gone or only behind throttle helper (not unconditional every call without guard).

### Step 5: Mark DONE in index.

## Test plan

- Existing PNG encode tests in `control_api.rs`.
- New pure test for throttle predicate if extracted.
- Manual smoke (optional): desktop session screenshot still returns an image — not required if unit tests cover encode path.

## Done criteria

- [ ] Decode hot path does not clone full RGBA on **every** frame unconditionally
- [ ] `capture_screenshot` still returns a frame after frames have been processed (logic preserved)
- [ ] `cargo test -p lumina-ffi --manifest-path rust/Cargo.toml` exits 0
- [ ] Clippy clean for lumina-ffi
- [ ] UniFFI exported signatures unchanged
- [ ] README status DONE

## STOP conditions

- `LuminaVideoFrame` change would break UniFFI Kotlin/Swift bindings regeneration requirement mid-plan — prefer throttle Option A to avoid bindgen.
- Another thread model makes `last_frame` updates unsafe — report; do not remove synchronization (`ENGINE.lock()` stays).

## Maintenance notes

- Reviewers: check worst-case screenshot staleness is acceptable (≤500ms).
- Follow-up: true zero-copy with Arc pixel buffers across FFI is a larger project.
