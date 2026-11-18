# 002 Bind native viewer operations to their connection

Planned at `6f7991d0`, November 17, 2026. P1, large effort, high fix risk. Focused implementation can start alongside Plan 001.

A VNC connect publishes a process-wide session slot. A stale engine can still reach the replacement through tokenless input, poll, clipboard, display and SSH calls. Separately, RDP and VNC inherit connection generation zero, so a delayed chooser cannot distinguish a reconnect that uses the same Kotlin engine.

## Scope and current state

- `rust/lumina-ffi/src/vnc.rs:114–180` creates the slot and returns a separate generation token on demand. `vnc_disconnect_for_session` uses it. Methods around `vnc_poll` and `send_input` resolve the global session.
- `shared/engine/src/commonMain/kotlin/com/lumina/engine/vnc/VncProtocolEngine.kt:189–210` serializes opening, token capture and close. Its ordinary operations still call tokenless bridge methods. RDP's `RdpProtocolEngine.kt` already tracks a native generation for its SFTP paths. `ProtocolEngine.sessionGeneration` defaults to zero.
- Kotlin/Native and JVM bridge declarations live under `shared/engine`. The Swift bridge lives in `shared/engine/lumina-ffi-ios/Sources/LuminaFfiBridge.swift`. Regenerate bindings through the existing platform scripts. Use `NativeGliffSession` in `rust/lumina-ffi/src/gliff.rs` as the reference for a retained native object with session-owned methods.
- `shared/ui/src/commonMain/kotlin/com/lumina/ui/viewmodel/session/SessionTransferController.kt` and `SessionFinderController.kt` already check the engine and generation captured at open time. Use those production entry points for the regression. Keep protocol codecs, certificate decisions and display geometry outside this work.

Compare these paths with `git diff 6f7991d0..HEAD -- rust/lumina-ffi shared/engine shared/ui`. If compatibility callers of the legacy FFI methods still ship, retain wrappers at the ABI edge with an explicit retirement plan.

## Work

1. Characterize two sequential owned VNC connections, delayed input/clipboard/transfer and late close. Start with a normal local RFB test server and the existing native session ownership tests. Use distinct hosts/frames in the fixture, and assert each connection sees only its own data and actions. Run `cargo test --locked --manifest-path rust/Cargo.toml -p lumina-vnc -p lumina-ffi`.
2. Return ownership from connect itself and make every product operation require it. Include frame/cursor reads, display change, input and release, literal paste, clipboard, and the SSH/Finder sidecar. Bind work to its original connection at admission and revalidate before publication after a suspension. Close cancels only its owner; a late open cannot publish to another owner. Keep network and disk work outside shared locks. Re-run the native tests and inspect remaining legacy product callers.
3. Expose a real generation for VNC and RDP in Kotlin. Test a picker opened under generation A that finishes after in-place reconnect B. Its staging is cleaned up and B gets zero uploads. Test the ordinary upload and close under each current generation. Generate fresh bindings with `./scripts/bindgen-kotlin.sh` and run `./gradlew :shared:engine:desktopTest :shared:ui:desktopTest -Plumina.nativeProfile=debug --no-daemon`.
4. Build current Android JNI and iOS libraries using `scripts/build-rust-mobile.sh` with the matching `MOBILE_SCOPE`. Verify both ABI/slice check scripts and compile the apps. Confirm ordinary connect, typing, pointer, clipboard, SFTP, reconnect and disconnect on the qualified packages. Use fixtures and authorized local computers.

Ready when no Kotlin or Swift product path crosses into an unowned VNC operation, stale callbacks are inert across replacement, the picker checks the actual generation, and current sessions retain their behavior. Keep APP-01/02 foreground privacy and ENG-02/03 display/protocol changes independently reviewable.
