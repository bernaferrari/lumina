# Screens Parity Plan (excluding visionOS)

Completed implementation epic `remote-m9q`. The [connection support matrix](../CAPABILITY_EVIDENCE.md#connection-support) records current behavior and qualification.

## Execution order

| Phase | Task | Beads | Status |
|-------|------|-------|--------|
| 1 | Bidirectional audio (host capture → viewer playback) | `remote-3fp` | Done for native capture and viewer playback |
| 2 | Session recording (viewer export) | `remote-2hi` | Done (`.lrec` + ffmpeg + toolbar) |
| 3 | Mobile host remote control | `remote-sdq` | Done (Android Accessibility) |
| 4 | Web parity (audio, files, displays, collab) | `remote-xig` | Done (gateway clipboard/audio/displays) |
| 5 | Drag-drop file transfer | `remote-t7g` | Done (desktop + Android + web) |
| 6 | macOS system audio via SCK | `remote-19s` | Done (`lumina-capture/sck-audio`) |
| 7 | Touch Bar / special keys | `remote-ez8` | Done (`LuminaTouchBarSheet`) |

## Bridge protocol gaps (VNC/RDP) — `remote-m9q` children

| Gap | Status |
|-----|--------|
| RDP RDPDR file browser (Kotlin + FFI) | Done |
| RDP audio playback | Unsupported |
| RDP mouse scroll | Done |
| RDP individual monitor selection | Unavailable. The viewer shows the negotiated RDP desktop. |
| Wake-on-LAN | Done |
| Bonjour `_rfb._tcp` discovery | Done |
| VNC cursor overlay | Done |
| VNC Extended Clipboard images | Done (SSH fallback retained) |
| RDP printer/smartcard stubs | Done (graceful NOT_SUPPORTED) |

## Current support

See [Connection support](../CAPABILITY_EVIDENCE.md#connection-support) for the current transport matrix and acceptance coverage.
