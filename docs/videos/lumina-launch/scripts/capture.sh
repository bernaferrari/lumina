#!/usr/bin/env bash
# Re-records every app screenshot used by the launch video from the production
# Compose UI. Run after any UI change, then re-render the video:
#
#   docs/videos/lumina-launch/scripts/capture.sh
#   (cd docs/videos/lumina-launch && npx hyperframes render --quality high --output renders/lumina.mp4)
set -euo pipefail

project="$(cd "$(dirname "$0")/.." && pwd)"
repo="$(cd "$project/../../.." && pwd)"
chrome="${CHROME:-/Applications/Google Chrome.app/Contents/MacOS/Google Chrome}"
desktops="$project/capture/desktops"
shots="$project/assets/shots"
mkdir -p "$desktops" "$shots"

# 1. The remote Omarchy screen, once per theme the video shows inside a session.
themes=$(sed -n 's/^  \["\([a-z0-9-]*\)".*/\1/p' "$project/capture/themes.js")
for theme in $themes; do
  "$chrome" --headless=new --disable-gpu --hide-scrollbars --allow-file-access-from-files \
    --force-device-scale-factor=1 --window-size=1920,1080 \
    --screenshot="$desktops/desktop-$theme-1.png" \
    "file://$project/capture/desktop.html?theme=$theme&ws=1" >/dev/null 2>&1
done
# Workspace 2 (Chromium + Spotify), for the film's opening swipe.
"$chrome" --headless=new --disable-gpu --hide-scrollbars --allow-file-access-from-files \
  --force-device-scale-factor=1 --window-size=1920,1080 \
  --screenshot="$desktops/desktop-tokyo-night-2.png" \
  "file://$project/capture/desktop.html?theme=tokyo-night&ws=2" >/dev/null 2>&1

# 2. The real composables, driven with fixture data (2x density).
cd "$repo"
LUMINA_MARKETING_SHOTS="$shots" LUMINA_MARKETING_DESKTOPS="$desktops" \
  ./gradlew :shared:ui:desktopTest --tests 'com.lumina.ui.marketing.MarketingShotsTest' --rerun -q

ls "$shots" | wc -l | xargs echo "screenshots:"

# 3. Takes: the real app being used (FilmRecorderTest), encoded for the film.
frames="$(mktemp -d)"
LUMINA_FILM_FRAMES="$frames" LUMINA_MARKETING_DESKTOPS="$desktops" \
  ./gradlew :shared:ui:desktopTest --tests 'com.lumina.ui.marketing.FilmRecorderTest' --rerun -q
takes="$project/assets/takes"
mkdir -p "$takes"
for pair in connected:connected-phone connected-mirror:connected-computer desk:desk; do
  ffmpeg -loglevel error -y -framerate 30 -i "$frames/${pair%%:*}/f%05d.jpg" \
    -vf "scale=in_range=full:out_range=tv,format=yuv420p" -c:v libx264 -profile:v high -level 4.2 -crf 14 -preset slow -movflags +faststart "$takes/${pair##*:}.mp4"
done
cp -f "$frames"/*.marks.json "$takes/"
rm -rf "$frames"
echo "takes: $(ls "$takes"/*.mp4 | wc -l)"
