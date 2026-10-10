"""Copy the app renders the site uses into public/shots as WebP.

Run after ../docs/videos/lumina-launch/scripts/capture.sh re-records the app:
    python3 scripts/sync-shots.py
"""
import pathlib
import sys

from PIL import Image

root = pathlib.Path(__file__).resolve().parent.parent
source = root.parent / "docs/videos/lumina-launch/assets/shots"
target = root / "public/shots"
themes = [line.split('"')[1] for line in (root / "lib/themes.ts").read_text().splitlines() if line.strip().startswith('["')]
themed = ["deck-live", "deck-windows", "deck-palette-theme"]
names = [f"{shot}-{theme}" for shot in themed for theme in themes] + [
    "phone-deck",
    "phone-deck-windows",
    "phone-deck-keyboard",
]

missing = [name for name in names if not (source / f"{name}.png").exists()]
if missing:
    sys.exit(f"Missing renders (run capture.sh first): {', '.join(missing)}")
target.mkdir(parents=True, exist_ok=True)
for name in names:
    Image.open(source / f"{name}.png").convert("RGB").save(target / f"{name}.webp", "WEBP", quality=84, method=6)
print(f"{len(names)} shots → {target.relative_to(root)}")
