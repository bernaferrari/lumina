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

## Release implications after the initial run

This run does not establish the requested 8.5–9/10 or public-release quality bar. The desktop Sunshine decode path, compositor stability, native video acceptance, and measured visual/input latency remain open. The comparison must use the same display, resolution, frame rate, network route, and test duration, and must name the different encoder and decoder paths. Frame cadence alone must not be presented as glass-to-glass latency.

Tracked work: `remote-r6je` (Hyprland crash), `remote-wgfq` (desktop Sunshine decode), `remote-m5ge` (native video acceptance), `remote-ne8j.1` (truthful session action failures).

## Desktop decoder follow-up

After the live run, the macOS VideoToolbox bridge was repaired to create H.264/HEVC format descriptions from stream parameter sets and submit length-prefixed NAL units. Six release-profile regression tests pass, including RGBA and zero-copy decoding of the captured Sunshine HEVC keyframe, H.264 keyframe and P-frame continuity, and rejection of incomplete replacement parameters. This resolves the reproduced local decoder failure, but it does not change the live stream or latency result above. A sustained Omarchy session remains unverified until the compositor crash is understood.

## Later same-day live video comparison

The September 29 compositor failure followed an AMDGPU `comp_1.1.0` ring timeout in a ChatGPT process at 11:39:01, a GPU reset at 11:39:02, then Hyprland's abort at 11:39:03. A September 28 Hyprland report has the same EGL/`CHyprOpenGLImpl::begin` signature; its kernel log records a `comp_1.2.0` timeout in Chromium immediately before reset. This sequence supports a GPU reset/context-loss explanation for the compositor abort, while leaving the original trigger uncertain. The later probes below did not produce another observed reset or compositor restart.

I then ran short, isolated video probes while leaving the daily Sunshine and companion services active. The native test host used the current source build on a separate UDP port and the existing host identity. All moving-scene runs showed the same 640×360, 30 fps `testsrc2` window on the same 1920×1080 Omarchy display over Tailscale, with a 1280×720, 60 fps, 8 Mbps stream request and a 10 second measurement window. The test pattern and host were stopped after each run.

| Path | Decoded frames / 10 s | First decoded frame | Decoded interval p50 / p95 | Other observations |
| --- | ---: | ---: | ---: | --- |
| Native Lumina software AV1, RGBA decode | 94 (9.4/s) | 1,342 ms | 85.19 / 106.34 ms | 97 encrypted packets; 5.92 ms QUIC RTT; 1.81 Mbps payload. |
| Sunshine VAAPI HEVC, RGBA decode | 368 (36.8/s) | 823 ms | 12.97 / 64.73 ms | 114 receiver drops; 4.40 / 5.80 ms host processing p50 / p95. This uses the decoder route called by the current desktop viewer, but does not include UniFFI transfer, Skia conversion, or display. |
| Sunshine VAAPI HEVC, zero-copy decode | 553 (55.3/s) | 793 ms | 15.58 / 26.51 ms | 8 receiver drops; 4.00 / 4.90 ms host processing p50 / p95; 5.18 Mbps payload. Experimental decoder-only path; the desktop Sunshine viewer does not use it. |
| Sunshine VAAPI H.264, zero-copy decode | 544 (54.4/s) | 954 ms | 16.99 / 26.54 ms | 7 receiver drops; 3.10 / 3.60 ms host processing p50 / p95; 5.15 Mbps payload. Experimental decoder-only path; the desktop Sunshine viewer does not use it. |

Source inspection after the probe found an important gap: the macOS Sunshine controller calls `SunshineConnection.pollDecodedFrame()`, passes full RGBA frames through UniFFI, and makes a Skia raster image in `SunshineVideoSurface.desktop.kt`. Its `VideoDecoder.decode()` call still uses VideoToolbox on this Mac, but copies pixels out of the decoded buffer. The experimental zero-copy runs called `VideoDecoder.decode_zero_copy()` directly and did not enqueue frames to a viewer surface. They measure possible decode headroom, not current app throughput. Even the RGBA probe omits UniFFI, Compose, Skia, and display work, so 36.8 fps cannot establish a displayed-frame rate. `remote-xieo` tracks integration of a native Sunshine surface with safe lifetime and screenshot behavior. An isolated native static-screen run also received and decrypted 5 packets and decoded 2 frames at 1280×720. Its low frame count was expected from unchanged-desktop suppression; it is not an interactive frame-rate measurement. The native benchmark previously labeled that silence as a five-second stall, so its timeout handling was corrected to respect the test deadline and expose silent intervals.

These are decoded cadence and startup measurements, not displayed frames or glass-to-glass input latency. The workload is consistent, but the codecs and encode paths differ by design: native Lumina used rav1e software AV1 while Sunshine used VAAPI H.264/HEVC. The existing Linux VAAPI encoder in Lumina is only a probe stub; enabling its feature does not provide hardware encode. A public-release claim still needs sustained viewer presentation, input and visual latency, reconnect/error cases, and a UI click-through. On this host, native software AV1 is substantially below the requested smoothness bar. Sunshine's existing desktop RGBA route also fell short of a 60 fps decoded cadence in this test; the zero-copy decoder result identifies a performance opportunity that still needs a safe native surface integration and live presentation verification.

The tested current-source host binary was then installed at `/home/ber/.local/bin/lumina-host-agent`, with the previous binary saved as `/home/ber/.local/bin/lumina-host-agent.backup-20260929`. Its existing systemd user service stayed in companion-only mode and restarted active. Two authenticated Mac-to-Omarchy control-only probes against the installed service returned 5 workspaces, 1 window, 12 actions, and no video stream. Sunshine remained active. This validates the installed companion path after replacement; it does not make the native software AV1 stream faster.

## Native viewer integration and current acceptance gap

The macOS desktop viewer now routes Sunshine VideoToolbox pixel buffers to an `AVSampleBufferDisplayLayer` view in the packaged app, with a bounded screenshot cache and an RGBA fallback when native presentation is unavailable. The presenter targets the concrete view captured at enqueue time, and the UI clears the connection's view pointer before destroying that view. The macOS host release build was also repaired for the current ScreenCaptureKit API. The release FFI and host binaries were staged into the app bundle; the FFI Mach-O UUID and exported Sunshine methods match the release build after app signing. Rust release tests, Kotlin desktop tests, ktlint, and bundle signature verification passed.

The packaged app initially exited before showing a window because its tray icon tried to convert a Compose painter before a Compose window had registered the graphics implementation. Delaying tray construction until the window attaches fixed startup; the UI controller then opened the home screen, selected the saved Omarchy host, and returned home with Cancel. Native view creation and teardown initially deadlocked the packaged macOS event loop; moving AppKit work to the active main-thread run loop and keeping teardown asynchronous made Cancel responsive again.

That live UI pass reached “Connecting video…” without opening a Sunshine socket. Source inspection found that the desktop `SunshineSession<Unit>` had never attached its logical surface, so the shared session waited in `WAITING_FOR_SURFACE`. The desktop controller now attaches `Unit` on construction, and the Sunshine-only screen starts its stream after connection. The native attach call now reports that its asynchronous view attachment was scheduled, instead of returning its still-unset completion flag. The final packaged app contains the rebuilt FFI dylib with the same Mach-O UUID as the release build; `codesign --verify --deep --strict`, Rust release build, Kotlin desktop tests, and ktlint passed. The Mac locked before this final package could be clicked through. Displayed cadence, screenshot UI flow, input response, and long-session recovery are still unverified. The 55.3 fps HEVC and 54.4 fps H.264 figures above remain decoder-only measurements.
