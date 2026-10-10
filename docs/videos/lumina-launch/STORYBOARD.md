# Storyboard

## v2, 2026-10-09 (32 s, 1920×1080)

The whole film is one Omarchy session: a Waybar on top, and each beat is a Hyprland workspace
that slides in (the bar's workspace number follows).

| # | Time | Beat | On screen |
|---|------|------|-----------|
| 1 | 0–3.6 | Swipe the phone. Hyprland moves. | Laptop and phone side by side. A thumb swipes the phone's workspace pill and the laptop slides to workspace 2 (Chromium + Spotify), then back. |
| 2 | 3.6–8.6 | Nine digits. | The laptop shows Invite a device and pushes into `482 913 076`. The phone types it and connects. "No account. No port forwarding. No cloud." |
| 3 | 8.6–14.2 | Not a picture of Hyprland. Hyprland. | Session tile with keybinding chips: Ctrl Alt 2 switches workspace, Ctrl Alt Space opens the palette, `theme` then ↵. |
| 4 | 14.2–20.2 | It wears your theme. All 22. | Twelve real session renders in 0.42 s steps. The film's own colors, the Waybar and a mako `omarchy-theme-set` toast repaint with each one. |
| 5 | 20.2–25.8 | A Waybar for your thumb. | The phone bar going through its states: spread workspaces, Windows, keyboard. Four short lines. |
| 6 | 25.8–32 | Remote desktop, the Omarchy way. | `lumina-omarchy install`. The Lumina icon lands in the Waybar, the pixel wordmark resolves, then the repo address. The pixel field keeps drifting to the last frame. |

## v3, 2026-10-09 (41 s): no fake frames, one idea per beat

Notes on v2: the swipe was too small to read, "nine digits" was sold as a headline when it's
table stakes, the session beat didn't say what it showed, the theme cascade strobed, and the
fake outer desktop (a Waybar around Lumina showing a desktop) made no sense.

| # | Time | Beat |
|---|------|------|
| 1 | 0–7.9 | Open close on the phone's bar: "Hyprland, on your phone." Ease to a medium shot (phone large, the computer beside it). A finger you can see swipes the workspace pill; the computer slides to workspace 2; "Swipe on your phone. Hyprland follows." Then back. |
| 2 | 7.9–11.7 | Pull back to both machines. Quietly connect: the computer shows its Lumina ID, the phone has it typed. One small line: "Connect with a Lumina ID or a QR code. No account, no cloud." The camera flies into the computer's screen. |
| 3 | 11.6–22.4 | The Lumina window is the frame. Three pushes, each named: workspaces in the header (the picture changes), every window in the sidebar, the Omarchy menu search. |
| 4 | 22.4–29 | Five themes, 1.25 s each, crossfading; the film's own colors glide with them. "Change your Omarchy theme. Lumina follows." |
| 5 | 29–35 | "A Waybar for your thumb." The phone bar: spread, Windows, keyboard. |
| 6 | 35–41 | The wordmark, "Remote desktop, the Omarchy way.", `lumina-omarchy install`, the repo. |

## v4, 2026-10-09 (38 s): a floating 3D stage

Notes on v3: no light themes; the transitions were plain crossfades and slides; not impressive.

- **Stage:** the Lumina window and the phone hang in perspective over a dark ground, lit by a
  glow in the theme's accent, with a vignette. The camera moves; nothing cuts.
- **Hook (0–3.6):** the session window rises out of depth and blur, tilted.
  "Your Hyprland, / from anywhere." in mask reveals; the window swings away.
- **Phone → computer (3.2–11.6):** both devices arrive angled toward each other. A push-in on
  the phone's bar makes the swipe huge, then a whip pan with motion blur lands on the computer
  mid-slide. Pull back, swipe back, connect quietly, then fly into the computer's screen.
- **Inside (10.8–19.6):** the screen becomes the floating Lumina window. The camera leans into
  the header chips, turns to the sidebar, then centers on the palette with the Gruvbox row lit.
- **Theme flood (19.6–25.8):** Enter, and each theme floods out in a circle from that row
  across the window, the glow and the ground: Catppuccin, Gruvbox, Retro 82, Osaka Jade,
  Everforest, home to Tokyo Night. Dark themes only.
- **Phone (25.8–32):** the phone rises and turns toward camera through spread, Windows, keyboard.
- **Close (32–38):** pixel wordmark, the line, `lumina-omarchy install`, the repo.

## v5, 2026-10-09 (42 s): the reasons to switch

Built on docs/POSITIONING.md, slogan "Omarchy, anywhere." Hook: "Remote desktop on Omarchy:"
AnyDesk / RustDesk / TeamViewer limits from their own docs, struck through, then
"Lumina. Omarchy, anywhere." Then Hyprland's own screencopy; not a picture of your desktop
(swipe + whip pan); built for thumbs; one command, then it's in your bar (QR pairing, no
browser); no account, no cloud, end-to-end encrypted; it wears your theme; close on the
slogan, the command and the repo.
