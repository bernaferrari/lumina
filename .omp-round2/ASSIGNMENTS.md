# Round-2 fix assignments

Read `.omp-round2/CONSTRAINTS.md` first. Findings + verifier-refined fixes: `/Users/bernardoferrari/.omp/agent/sessions/-Documents-kotlin-remote/2026-08-25T03-35-46-974Z_01a036fd-061e-77a4-86e6-6e8a9dca7d3e/local/round2-verified.json` (follow `verdict.fix_corrected` over original `fix`).

Global rules: NO builds/tests/linters/formatters/git (orchestrator gates at end). Smallest correct change, match repo style. Report cross-file edits you had to make outside your list.

## RustDecode (correctness-rust#0)
Owns: rust/lumina-decode/native/vt_decode_bridge.m, rust/lumina-decode/native/vt_decode_bridge.h
- Heap-allocate the per-submission VtDecodeFrameContext in both vt_decode_frame and vt_decode_frame_zero_copy; set session->submit_live=1 and session->pending_ctx=ctx before VTDecompressionSessionDecodeFrame; free ctx only in the callback or on timeout cleanup; handle malloc failure.

## RustFfiSession (correctness-rust#1, correctness-rust#5, tests#2)
Owns: rust/lumina-ffi/src/session_api.rs, rust/lumina-ffi/src/host.rs
- #1: fix MoQ delegation double-gate — connect() must not hold the gate while delegating to connect_moq_viewer() (drop guard first or add reentrancy-exempt path per fix_corrected).
- #5: host.rs MSG_FILE_CHUNK error arm ACKs transfer_written_bytes(&id).unwrap_or(0) instead of fabricated offset+len (mirror host-agent control.rs:342-348; import from lumina_core::file_transfer).
- tests#2: #[cfg(test)] coverage for begin_connect/ConnectGuard/epoch (pre-set connecting/connected rejection, guard-drop reset, disconnect-between-guard-and-publish).

## RustTransport (correctness-rust#2, tests#1, tests#3)
Owns: rust/lumina-transport/src/quic.rs, rust/lumina-ffi/src/control_api.rs
- #2: split_sender early-returns Arc::clone of existing shared_send on second call.
- tests#1: make build_clipboard_payload pub(crate); move the three clipboard-cap tests from session_api.rs's mirror into control_api.rs's real-function tests; delete the hand-copied mirror + its comment.
- tests#3 lives in viewer_pump.rs — do NOT edit it; instead report the exact helper signature you'd need exported from lumina-decode. SKIP if not feasible without touching viewer_pump.rs.

## RustWebRtc2 (correctness-rust#3, correctness-rust#4, correctness-rust#6)
Owns: rust/lumina-ffi/src/webrtc_transport.rs, rust/lumina-ffi/src/file_api.rs
- #3: publish WEBRTC state only AFTER server_handshake_webrtc succeeds; tear connection down before returning Err on handshake failure; add generation epoch to WebRtcEngineState per fix_corrected.
- #4: route file_api.rs start_file_transfer_to/request_remote_file_download/fetch_remote_directory through webrtc_transport when connected — including the spawned transfer thread's direct sends (per fix_corrected gap 1) and inbound MSG_FILE_START/CHUNK/DONE handling with progress callback (gap 2).
- #6: WebRTC relay-host MSG_FILE_CHUNK error arm ACKs durable offset via transfer_written_bytes.

## KotlinEvents (kotlin#0, kotlin#1, kotlin#3, kotlin#4, tests#0)
Owns: shared/engine/src/commonMain/kotlin/com/luminaflex/engine/rdp/RdpProtocolEngine.kt, shared/engine/src/commonMain/kotlin/com/luminaflex/engine/vnc/VncProtocolEngine.kt, shared/ui/src/commonMain/kotlin/com/luminaflex/ui/viewmodel/SessionEngineObserver.kt, shared/ui/src/commonMain/kotlin/com/luminaflex/ui/viewmodel/SessionViewModel.kt, shared/engine/src/androidMain/kotlin/com/luminaflex/engine/host/AndroidHostService.kt
- kotlin#0: wire observeConnectionEvents collection into SessionEngineObserver (onConnectionEvent callback + collectLatest launch in observe()).
- kotlin#1: VncProtocolEngine emits ConnectionEvent.UnrecoverableError/Reconnecting via MutableSharedFlow override instead of throwing into println handler.
- SessionViewModel reduces events to RECONNECTING (reconnectingStatusMessage) / ERROR states; wire scheduleAutoReconnect through SessionLifecyclePolicy.autoReconnectDecision replacing inline duplication (tests#0), keep cancel-bail semantics per fix_corrected, track+cancels the delay Job in disconnect/retryConnect/close.
- kotlin#3: consult autoReconnectDecision for the begin-time status gate.
- kotlin#4: @Volatile frameIntervalNs in AndroidHostService.

## KotlinRecorder (kotlin#2)
Owns: shared/ui/src/commonMain/kotlin/com/luminaflex/ui/platform/SessionRecorderStorage.kt
- Stream frames to disk: open buffered okio Sinks at start(), write each frame through them (periodic flush), close at stop(); keep LREC1 framing byte-identical so export/playback code is untouched. Per fix_corrected: tolerate/handle a truncated tail from a crashed session.

## CiBuild2 (build-ci#0, build-ci#1, build-ci#2)
Owns: .github/workflows/ci.yml, .github/workflows/docs.yml, CONTRIBUTING.md (CI section only)
- #0: android job builds liblumina_ffi with the SHIPPED feature matrix (webrtc,mobile-vpx-decode,mobile-openssl,vnc-sftp,audio-encode + vendored OPUS_*/VPX_* env plumbing) per fix_corrected — prefer invoking scripts/build-rust-mobile.sh release if it encapsulates this; keep readelf verification.
- #1: document CODECOV_TOKEN requirement in CONTRIBUTING CI prerequisites.
- #2: timeout-minutes on docs.yml jobs.

## DocsI18n2 (docs-i18n#0..#4)
Owns: shared/ui/src/commonMain/composeResources/values*/strings.xml, shared/engine/src/androidMain/res/, app/android/src/main/res/values*, CONTRIBUTING.md (Windows section), rust/lumina-moq/README.md, config/default.yaml, shared/domain/src/commonMain/kotlin/com/luminaflex/domain/model/AppConfig.kt
- #0: delete the 3 unreferenced EN-only keys (settings_advanced_desc, settings_codec_caps, settings_codec_caps_desc).
- #1: externalize hardcoded Android notification/accessibility strings then translate de/es/fr/pt (engine 8 strings + app 1 string per locale) per fix_corrected corrections.
- #2: update CONTRIBUTING Windows section to the real windows-rust job steps.
- #3: lumina-moq README ./dev/relay → make moq-relay hint.
- #4: remove dead app.language knob (AppConfig field + default.yaml line 5) — safe vs persisted configs since serde defaults ignore missing keys; verify no consumer exists first.

NOTE on overlap: DocsI18n2 touches CONTRIBUTING.md Windows section; CiBuild2 touches its CI-prerequisites section — different sections of one file, coordinate via hub if needed.
