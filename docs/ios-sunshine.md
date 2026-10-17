# Sunshine on iOS

Android and iOS use `SunshineSession` in `commonMain` for request validation,
surface replacement, ordered bounded input, failure states, frame timeout, and
cleanup. Surface replacement waits for the old native session to close. Shared
Compose code owns Touch/Trackpad gestures, inertia, zoom, themes, menus, and the
adjustable screen/Hyprland-control split.

The iOS adapter only bridges pairing, the existing Rust Sunshine connection,
and instance-owned UIKit video/audio surfaces. `LuminaSunshineStream.swift` converts
H.264/HEVC Annex-B access units into Core Media samples and presents them through
Apple's `AVSampleBufferDisplayLayer`. Compressed samples stay ordered; decoded
pixel buffers never cross Kotlin. AV1 is not advertised on this path. iOS device
codec availability is hardware-checked; the simulator permits software H.264.
Backgrounding detaches the surface; returning to the foreground reattaches it.
The desktop target is intentionally separate and uses its bounded software
playback fallback where the host platform supports it, while pairing remains
available independently. Sunshine audio is validated and bounded in the native
session; Android and desktop drain decoded Opus through bounded timestamp-paced
playback buffers, and iOS drains generated PCM frames through a bounded
`AVAudioPlayerNode` queue. The native session
negotiates Sunshine's RI-key control/video/audio encryption modes, rejects
unknown or unsupported flags before launch, and keeps the legacy input envelope
only for sessions that do not negotiate control-v2. Control-v2 authenticates
input with the four-byte control header (type and payload length) inside its
ordered authenticated envelope. The NV input header follows it intact; the
legacy input cipher is not applied twice.

## Building

Install the `aarch64-apple-ios` and `aarch64-apple-ios-sim` Rust targets and use
`scripts/build-rust-mobile.sh release` to regenerate the native XCFramework and
Swift bindings together. Bindings must come from the mobile library, which
includes the VPX APIs used by the existing non-Sunshine decoder.

Gradle tracks Swift source additions, compiled native libraries, and public
selectors so CocoaPods and Kotlin interop are rebuilt when needed:

```sh
./gradlew :app:ios:linkDebugFrameworkIosSimulatorArm64
./gradlew :shared:ui:compileKotlinIosArm64
```

The repository's iOS target produces a `Lumina` framework and exposes
`MainViewController()`. The in-repository SwiftUI shell
([`app/ios/native`](../app/ios/native/README.md)) embeds it, but is not a signed,
distributable app. An embedding app must link/embed `LuminaFfi`, provide local-network usage
text (`NSLocalNetworkUsageDescription`), and configure its normal signing and
bundle settings. No Sunshine web credentials are embedded in the application.

## Validation and limits

On September 17, 2026, an isolated iPhone 16 Pro simulator probe used this Swift
bridge and the matched Rust library to pair with an Omarchy Sunshine host and
present 1,051 H.264 samples in 35 seconds. The display layer reported `.rendering`.
The complete simulator framework linked, and the iOS device UI/shared test/
Android APK build jobs completed. Those are compile/test observations, not
physical-device runtime evidence. The live probe validates native pairing,
transport, and presentation; it is not a claim of
physical-iPhone latency, energy use, HEVC, or full-app touch acceptance.

The host-side semantic text path uses bounded `wtype` or `wl-copy` delivery on
Linux when advertised. The shared companion keyboard falls back to bounded
native Sunshine UTF-8 input when `paste_text` is unavailable; live editor,
keyboard-layout, and composition acceptance remain unverified. Sustained stream
stability remains tracked separately (`remote-sx7`). This integration covers
video, native iOS audio queue wiring, and existing mouse/key input.
Physical-device, public/off-site, and current packaged-XCFramework runtime
acceptance are recorded as unknown in the
[capability/evidence manifest](CAPABILITY_EVIDENCE.json), not as CI passes.


September 18 packaging note: shared Kotlin UI compiles with the compact deck,
inline keyboard, and zoom-follow changes. Sunshine Desktop resume recovery and
the appended HostBusy error are present in native source; Android ARM64 JNI has
been rebuilt. The release iOS XCFramework and Swift/C bindings were rebuilt
locally from the current Rust source, and `check-ios-artifact.sh` passed for the
device and simulator slices. This is still not a signed Xcode app or physical-
device runtime evidence.
