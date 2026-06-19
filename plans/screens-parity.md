# Screens Parity Plan (excluding visionOS)

Epic: `remote-m9q` (closed)

## Execution order

| Phase | Task | Beads | Status |
|-------|------|-------|--------|
| 1 | Bidirectional audio (host capture → viewer playback) | `remote-3fp` | Done (native path + RDP RDPSND playback) |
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
| RDP audio playback | Done |
| RDP mouse scroll + multi-monitor | Done |
| Wake-on-LAN | Done |
| Bonjour `_rfb._tcp` discovery | Done |
| VNC curtain via SSH | Done |
| VNC cursor overlay | Done |
| VNC Extended Clipboard images | Done (SSH fallback retained) |
| RDP printer/smartcard stubs | Done (graceful NOT_SUPPORTED) |

## Screens feature checklist

| Feature | Target |
|---------|--------|
| Relay (Screens Connect) | Done |
| Multi-display | Done (native + RDP displaycontrol + VNC ExtendedDesktopSize) |
| Curtain mode | Done (native + VNC SSH) |
| Clipboard | Done (text + image all paths) |
| File transfer | Done (native, VNC SFTP, RDP share, web) |
| Audio | Done |
| Session recording | Done |
| Mobile host control | Done (Android) |
| Drag-drop files | Done |
| Touch Bar keys | Done |
| Wake-on-LAN | Done |
| LAN VNC browse | Done (`_rfb._tcp`) |