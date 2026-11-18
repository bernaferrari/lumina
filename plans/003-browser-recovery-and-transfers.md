# 003 Preserve browser files across connection recovery

Planned at `6f7991d0`, November 17, 2026. P1, medium effort, medium fix risk. Independent of native viewer work.

The current browser file controller can report a successful download with missing bytes. Separately, the relay forgets the ICE restart generation of a healthy active session after ten minutes without a signaling write.

## Scope and current state

- `app/web/src/session-control.js:13–20` makes `isCurrent` require both same endpoint and the current connected bit. `app/web/src/app.js:634–642` deliberately flips that bit while recovering on the same endpoint.
- `app/web/src/session-files.js:249–273` counts arrivals before enqueueing a disk write, then checks transport readiness when that write runs. The EOF waits for the queue but can report success when a queued write skipped. The upload loop also conflates a recovering connection and a retired endpoint.
- `rust/lumina-relay/src/util.rs:643` prunes WebRTC signaling by last-write age. Active authenticated reads update session activity instead. `routes/webrtc_routes.rs:213–226` expects the original answer and restart consent when accepting the next generation.
- In scope are these modules, `app/web/src/webrtc.js` and `host.js` where recovery state requires changes, and their current tests. Use the normal file controller and authenticated signaling route. Keep cryptography, support-code issuance and PWA caching outside this change.

Compare the anchors with `git diff 6f7991d0..HEAD -- app/web rust/lumina-relay`.

## Work

1. Add a download regression to `app/web/test/file-download.test.mjs`. Queue two small ordinary writes, hold the first across a same-endpoint recovery, then complete EOF. Assert either exact committed bytes and Saved, or a deliberate abort with retry. A replaced endpoint must abort its writer. Add the analogous upload interruption assertion and cover a chooser that returns after its opening endpoint retires.
2. Define endpoint ownership independently from write readiness. Accepted download chunks should complete for the same owner or explicitly invalidate its writer. Publish a success after committed count and writer close. For uploads, either wait within the existing recovery deadline or retire the transfer and show a usable retry. Run `node --test app/web/test/*.test.mjs` and require zero failures.
3. Keep the minimum per-session restart state with the live authenticated lease. Expire obsolete candidates and payloads independently. Exercise an active room with a controlled clock past the TTL, successive accepted restart generations, an ended room and the host's transient answer preparation failure. Use the current relay unit/integration layouts. Expect zero from `cargo test --locked --manifest-path rust/Cargo.toml -p lumina-relay`.
4. Exercise direct and forced TURN on the staged release build. Preserve access, confirm the same session recovers, compare exact saved bytes and check an upload retry. Record real route, app/relay revisions and outcomes.

Ready when no successful download has a short write, retired endpoints cannot finish a transfer, and established long-lived sessions can restart ICE using the original authenticated session. Keep a bounded memory policy for relay signaling state.
