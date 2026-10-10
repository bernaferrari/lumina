# Lumina launch film

"Two machines, one Hyprland": a 32-second, 1920×1080 HyperFrames film staged as
one Omarchy session. A phone moves a laptop's Hyprland, nine digits connect them,
and the whole film repaints through Omarchy themes. Every app image is a real
Compose render. See BRIEF.md and STORYBOARD.md.

## Re-record after a UI change

```sh
docs/videos/lumina-launch/scripts/capture.sh      # ~90 s: desktop mocks + Compose renders → assets/shots
cd docs/videos/lumina-launch
npx hyperframes check
npx hyperframes render --quality high --output renders/lumina-launch.mp4
```

- `capture/desktop.html?theme=<id>` is the remote Omarchy screen drawn inside the
  session. `capture/themes.js` mirrors `OmarchyWebsiteThemes.kt`.
- `shared/ui/src/desktopTest/.../marketing/MarketingShotsTest.kt` drives the real
  composables (home, session deck, Windows sidebar, palette, phone deck, themes) with
  fixture data at 2× density. It is a no-op unless `LUMINA_MARKETING_SHOTS` is set.
- `npx hyperframes preview` opens Studio for timeline edits.

The film is silent so it reads on autoplay-muted feeds. To add music, place a track in
`assets/` and add `<audio id="bgm" src="assets/<file>" data-start="0" data-duration="32">`
inside `#root`.
