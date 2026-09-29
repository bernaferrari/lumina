# Omarchy live acceptance, 2026-09-29

## Test setup

- Viewer: macOS on Apple M2 Max, using the current source checkout and the packaged desktop app.
- Host: Omarchy 4.0.4, Hyprland 0.56.2, AMD Radeon RX Vega 56/64, one 1920×1080 60 Hz display.
- Route: both computers on the user's Tailscale network. The test host was bound to a separate UDP port; the daily companion service was left running.
- Sunshine: installed 2026.516.143833-4.1. Its startup probe selected VAAPI H.264 and HEVC encoders; AV1 VAAPI was unavailable on this GPU.
- Native Lumina: the installed September 18 host used direct Hyprland screencopy and software rav1e AV1. The current source host was built separately in a temporary directory.

## Observed results

| Check | Result | Evidence and limit |
| --- | --- | --- |
| SSH access | Pass | The requested key authenticated as the remote account. `authorized_keys` contained one entry whose SHA-256 fingerprint matched the Mac public key. |
| Current Linux source build | Pass after fixes | `cargo build --release -p lumina-host-agent` completed on Omarchy after repairing the PipeWire import, macro arguments, and mutable buffer access in `wayland_portal.rs`. |
| Current encrypted control session | Pass | A Mac probe connected to a temporary current-source, companion-only Omarchy host twice. Each snapshot returned 5 workspaces, 1 window, and 12 actions; neither connection received a video stream. The daily companion service was not replaced. |
| Sunshine stream setup | Partial | The host selected VAAPI H.264 during a paired stream attempt. The Mac desktop HEVC decoder capability check returned unavailable, while H.264 failed at VideoToolbox frame submission. No sustained decoded session was obtained. |
| Host stability | Fail | During the video attempt, Hyprland aborted and restarted in safe mode. Its crash report named `CHyprOpenGLImpl::begin` and recorded `eglDupNativeFenceFDANDROID` / `EGL_BAD_PARAMETER`. This is a temporal association, not proof that Lumina or Sunshine caused the compositor fault. Sunshine stopped with the old graphical session. The Sunshine user service and original Lumina companion service were subsequently verified active. |
| Native video and speed comparison | Not measured | The installed September 18 native host rejected the current viewer handshake. The rebuilt current host has passed the control-only check, but a video probe was deferred after the compositor crash. There is no defensible FPS, latency, or Sunshine-versus-native speed result yet. |
| Packaged desktop UI | Build and tests pass; manual acceptance open | `:app:desktop:createDistributable`, `:shared:ui:desktopTest`, and `:shared:ui:ktlintCheck` passed. The UI automation controller timed out attaching to the Compose macOS window, so live click-through was not verified. |

## Release implications

This run does not establish the requested 8.5–9/10 or public-release quality bar. The desktop Sunshine decode path, compositor stability, native video acceptance, and measured visual/input latency remain open. The comparison must use the same display, resolution, frame rate, network route, and test duration, and must name the different encoder and decoder paths. Frame cadence alone must not be presented as glass-to-glass latency.

Tracked work: `remote-r6je` (Hyprland crash), `remote-wgfq` (desktop Sunshine decode), `remote-m5ge` (native video acceptance), `remote-ne8j.1` (truthful session action failures).

## Desktop decoder follow-up

After the live run, the macOS VideoToolbox bridge was repaired to create H.264/HEVC format descriptions from stream parameter sets and submit length-prefixed NAL units. Six release-profile regression tests pass, including RGBA and zero-copy decoding of the captured Sunshine HEVC keyframe, H.264 keyframe and P-frame continuity, and rejection of incomplete replacement parameters. This resolves the reproduced local decoder failure, but it does not change the live stream or latency result above. A sustained Omarchy session remains unverified until the compositor crash is understood.
