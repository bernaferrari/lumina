# Lumina · Play listing

Built with [Screenshot Studio](studio/). Read `~/Documents/screenshot-studio/PLAYBOOK.md` first.

| Change | File |
| --- | --- |
| Cards, order, captures | `gallery.json` |
| Words per language | `<locale>/copy.json`, `<locale>/listing.json` |
| Look | `theme.css`, `theme.js` |
| Canvas and capture sizes | `profiles.json` |
| Scene tour and host desktop | `capture-emulator.py`, `host/` (build and runs: `studio.json` → `capture`) |

```sh
LUMINA_HOST=user@omarchy LUMINA_ADDRESS=100.64.0.7:4435 node store-listing/studio/recapture.cjs   # build, capture, export
node store-listing/studio/server.cjs 8790        # editor
node store-listing/studio/export.cjs --locale en-US
```
