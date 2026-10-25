---
workflow: general-video
flow: automation
storyboard: no
message: "Your Omarchy, on your phone. For real."
destination: x-feed
aspect: 1920x1080
language: en
length: 30s
angle: real-footage demo
---

## Intent

A new Lumina film after five versions that rebuilt the UI and staged it. The user asked for
something realistic and minimally great: the clip that gets 10k likes on X and a repost from
DHH. Silent, so it reads on muted autoplay.

## Assets

- capture/omarchy.mp4 — Omarchy's real screen (gpu-screen-recorder, HDMI-A-2, 1920×1080 60 fps), one scripted take.
- capture/phone.mp4 — the Lumina Android app in the same take (adb screenrecord, 1080×2400).
- capture/marks.json — wall-clock event times from the take script, used to sync the two.

## Notes

- Every product frame is real capture. No mock UI, no 3D stage, no feature list.
- Beats: ask to connect and allow; the live desktop on the phone; swipe workspaces; pick a
  window up and drop it on another workspace; a theme change both screens wear; close on
  `curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | bash`
  and github.com/bernaferrari/lumina.
- Copy: one short line per beat at most, JetBrains Mono. Palette from Omarchy's Tokyo Night.
- Earlier films live in ../lumina-launch (v1–v5).
