# Omarchy menu integration

Verified against the installed Omarchy Quickshell shell on 2026-09-17.

The top-left widget (`shell/plugins/menu/BarWidget.qml`) invokes
`omarchy-shell shell toggle omarchy.menu '{"menu":"root"}'`. This is the
Omarchy menu, not a menu owned by Hyprland itself.

## Shared source

The shell's `Menu.qml` / `MenuModel.js` read:

- `$OMARCHY_PATH/default/omarchy/omarchy-menu.jsonc`
- `~/.config/omarchy/extensions/omarchy-menu.jsonc`

Entries are merged by ID, preserving default order and appending new extension
IDs. Dotted IDs imply parents; explicit `parent` overrides that relationship.
`when` controls visibility; `checked` controls checkmarks. The shell watches
both files. Lumina refreshes its bounded host-side cache every five seconds.

The observed root order is Apps, Learn, Trigger, Style, Setup, Install, Remove,
Update, About, System. The previous Lumina importer discarded all but four
toggles and themes, which explains the different menu even with the right theme.

Lumina now imports the complete static action tree and supplies the current
Omarchy providers for apps, fonts, and power profiles. Apps use the same XDG
applications directories and `default/omarchy/launcher.hides` filter, launch via
`uwsm-app -- gtk-launch`, and are sorted alphabetically. App metadata is resolved
on the host; desktop `Exec` strings are not sent to the phone.

Third-party providers may export bounded, host-owned JSON at
`$XDG_RUNTIME_DIR/omarchy/menu/providers.json`:

```json
{"providers":{"weather":[{"label":"Today","value":"today","current":true,"icon":"","action":"omarchy-weather today"}]}}
```

An extension entry can consume it with `"provider":"weather"`. The host
accepts at most 32 providers, 512 rows per provider, and a 256 KiB export;
row text is bounded and control-character checked. IDs are derived from the
provider menu ID and value bytes, so they remain stable across row reordering.
Export actions are host configuration and are never serialized to the phone.

## Action boundary

The authenticated phone sends a menu item ID. The host reloads its local catalog,
checks that the item remains visible, and resolves its action from the local
Omarchy definition. Client-supplied shell commands are never accepted. Like
Omarchy itself, local menu extensions are trusted host configuration and can
provide shell commands. Visibility checks are bounded by a subprocess timeout.
`target` rows are links only to exact, existing local submenu IDs. The host
materializes their bounded target children under stable link IDs for the current
companion menu hierarchy; unknown targets are omitted and links never become
commands.
Watch-only sessions cannot invoke actions. The phone confirms disruptive system,
removal, and configuration-reset actions before sending them.

## Limits

This is a shared-source adapter, not an export of Quickshell's live QML model.
Third-party providers must use the documented local export; arbitrary provider
commands or paths supplied by the phone are unsupported. Application
rows use host-resolved desktop-entry icons: PNG assets and SVG assets rasterized
by the host’s `rsvg-convert` (librsvg), with bounded dimensions and payloads.
Desktop-entry icon keys retain their case, and large themes use direct filename
lookup within a bounded directory walk.
Menu glyphs come from the same `icon` and `iconFont` fields consumed by
`shell/plugins/menu/Menu.qml`. The host rasterizes glyphs through librsvg and
fontconfig, using `iconFont`, then `OMARCHY_MENU_FONT`, then `monospace`, matching
`shell/Commons/Style.qml`. No per-category mobile icon mapping is maintained.
The existing asset channel marks these as `menu_glyph`; shared UI tints their
alpha mask with the current foreground while leaving application artwork intact.
The agent must inherit `OMARCHY_MENU_FONT` when that override is used; temporary
font overrides passed directly to a single Quickshell popup are not persisted
menu configuration and are not mirrored.
Desktop-dependent commands (for example an interactive theme picker) open their
normal host UI and remain usable through the live video.
