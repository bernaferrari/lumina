#!/usr/bin/env bash
# Attach the native presenter to a real JAWT/Skiko canvas from the packaged desktop app.
#
# Requires: macOS with a logged-in GUI (WindowServer) session, the packaged app image
# from `./gradlew :app:desktop:createDistributable`, and the matching native library
# from `./scripts/build-rust.sh [release]` (set LUMINA_NATIVE_PROFILE=release for it).
# It opens a window, so it is a packaging/acceptance-gate check, not part of the
# hermetic scripts/test-workflows.py gate.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP="$ROOT/app/desktop/build/compose/binaries/main/app/Lumina.app"
PROFILE=${LUMINA_NATIVE_PROFILE:-debug}
LIBRARY="$ROOT/rust/target/$PROFILE/liblumina_ffi.dylib"
if [[ "$(uname -s)" != Darwin ]]; then
  echo "error: the JAWT presentation check requires macOS" >&2
  exit 1
fi
for required in "$APP/Contents/app" "$LIBRARY"; do
  if [[ ! -e "$required" ]]; then
    echo "error: missing $required; build the desktop app image and native library first" >&2
    exit 1
  fi
done
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$APP/Contents/app:$APP/Contents/app/*" \
  "$ROOT/scripts/fixtures/LuminaCanvasProbe.java" "$LIBRARY"
