#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP="$ROOT/app/desktop/build/compose/binaries/main/app/Lumina.app"
PROFILE=${LUMINA_NATIVE_PROFILE:-debug}
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$APP/Contents/app:$APP/Contents/app/*" \
  "$ROOT/scripts/fixtures/LuminaCanvasProbe.java" "$ROOT/rust/target/$PROFILE/liblumina_ffi.dylib"
