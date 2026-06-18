# Screens Parity Plan (excluding visionOS)

Epic: `remote-1y2`

## Execution order

| Phase | Task | Beads | Status |
|-------|------|-------|--------|
| 1 | Bidirectional audio (host capture → viewer playback) | `remote-3fp` | **In progress** |
| 2 | Session recording (viewer export) | `remote-2hi` | Started (desktop `.lrec`) |
| 3 | Mobile host remote control | `remote-sdq` | Started (Android Accessibility) |
| 4 | Web parity (audio, files, displays, collab) | `remote-xig` | Started (gateway + web audio) |
| 5 | Drag-drop file transfer | `remote-t7g` | Open |
| 6 | macOS system audio via SCK | `remote-19s` | Open |
| 7 | Touch Bar / special keys | `remote-ez8` | Open |

## Phase 1 — Audio (Screens must-have)

- Host: `cpal` capture → Opus encode → `MSG_AUDIO_FRAME` on control channel
- Viewer: Opus decode in FFI → PCM → `RemoteAudioPlayer` (desktop/Android live)
- Web: gateway decodes to PCM → `audio_pcm` WebSocket events → Web Audio API
- Follow-up: macOS loopback via ScreenCaptureKit (`remote-19s`), iOS AVAudioEngine playback

## Phase 2 — Session recording

- Desktop: `SessionRecorder` writes `~/.luminaflex/recordings/<session>/video.lrec` + `audio.lrec`
- Follow-up: MP4/WebM export via ffmpeg, UI toggle in session toolbar

## Phase 3 — Mobile host control

- Android: `AndroidRemoteInputInjector` AccessibilityService + `HostInputCallback` FFI
- iOS host control: limited by platform; document + future IOHID/private APIs out of scope

## Phase 4 — Web parity

- Gateway forwards: clipboard, displays, collab, files, audio
- Web client: audio playback live; displays counted in status; file/collab UI next

## Screens feature checklist

| Feature | Target |
|---------|--------|
| Relay (Screens Connect) | Done |
| Multi-display | Done (native); web status only |
| Curtain mode | Done |
| Clipboard | Done |
| File transfer | Native done; web in progress |
| Audio | Phase 1 |
| Session recording | Phase 2 |
| Mobile host control | Phase 3 (Android) |
| Drag-drop files | Phase 5 |
| Touch Bar keys | Phase 7 |