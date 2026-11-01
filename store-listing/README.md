# Lumina · Play listing

Built with [Screenshot Studio](https://github.com/bernaferrari/screenshot-studio).

| Change | File |
| --- | --- |
| Cards, order, captures | `gallery.json` |
| Words per language | `<locale>/copy.json`, `<locale>/listing.json` |
| Look | `theme.css`, `theme.js` |
| Canvas and capture sizes | `profiles.json` |
| Scene tour and host desktop | `capture-emulator.py`, `host/` (build and runs: `studio.json` → `capture`) |

```sh
LUMINA_HOST=user@omarchy LUMINA_ADDRESS=100.64.0.7:4435 npx screenshot-studio recapture   # build, capture, export
npx screenshot-studio studio --open              # editor
npx screenshot-studio export --locale en-US
```
