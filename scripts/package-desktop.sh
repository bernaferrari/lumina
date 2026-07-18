#!/usr/bin/env bash
# One-click desktop package: Rust host binary + Compose desktop installer.
#
# macOS:  ./scripts/package-desktop.sh        → dist/*.dmg (+ host agent in app resources when possible)
# Linux:  ./scripts/package-desktop.sh        → deb via gradle if available
# Windows:./scripts/package-desktop.sh        → msi via gradle if available
#
# Env:
#   SKIP_RUST=1     skip cargo release host build
#   SKIP_GRADLE=1   only stage host agent via build-release.sh
#   CODESIGN_IDENTITY  optional macOS codesign (passed through)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

DIST="${DIST:-$ROOT/dist}"
mkdir -p "$DIST"

OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
echo "==> Package desktop (os=${OS})"

if [[ "${SKIP_RUST:-0}" != "1" ]]; then
  echo "==> Release host agent (+ gateway for LAN web)"
  cargo build --release \
    -p lumina-host-agent \
    -p lumina-web-gateway \
    --manifest-path rust/Cargo.toml
fi

HOST_BIN="$ROOT/rust/target/release/lumina-host-agent"
GW_BIN="$ROOT/rust/target/release/lumina-web-gateway"
if [[ ! -x "$HOST_BIN" ]]; then
  echo "FAIL: missing $HOST_BIN — run without SKIP_RUST"
  exit 1
fi

# Stage CLI host bundle (always): double-click alternative for power users.
STAGE="$DIST/lumina-host-bundle"
rm -rf "$STAGE"
mkdir -p "$STAGE/bin" "$STAGE/scripts"
cp "$HOST_BIN" "$STAGE/bin/lumina-host-agent"
[[ -x "$GW_BIN" ]] && cp "$GW_BIN" "$STAGE/bin/lumina-web-gateway"

cat > "$STAGE/share-screen.sh" <<'EOF'
#!/usr/bin/env bash
# Double-click / run to share this screen on the LAN (optional web gateway).
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
export PATH="$DIR/bin:$PATH"
HOST_BIND="${HOST_BIND:-0.0.0.0:4433}"
WS_BIND="${WS_BIND:-0.0.0.0:8090}"
DEVICE_PASSWORD="${DEVICE_PASSWORD:-${LUMINA_DEVICE_PASSWORD:-}}"
FPS="${FPS:-60}"
BITRATE="${BITRATE:-12000}"

cleanup() { jobs -p | xargs kill 2>/dev/null || true; }
trap cleanup EXIT INT TERM

EXTRA=()
if [[ -n "$DEVICE_PASSWORD" ]]; then
  EXTRA+=(--device-password "$DEVICE_PASSWORD")
  echo "E2EE device password set (gateway native FS enabled when gateway starts)"
fi

echo "Starting Lumina host on ${HOST_BIND}…"
lumina-host-agent --bind "$HOST_BIND" --fps "$FPS" --bitrate-kbps "$BITRATE" "${EXTRA[@]}" &
sleep 1

if [[ -x "$DIR/bin/lumina-web-gateway" ]]; then
  GW_EXTRA=()
  [[ -n "$DEVICE_PASSWORD" ]] && GW_EXTRA+=(--device-password "$DEVICE_PASSWORD")
  echo "Starting web gateway on ${WS_BIND}…"
  lumina-web-gateway --host "127.0.0.1:${HOST_BIND##*:}" --ws-bind "$WS_BIND" "${GW_EXTRA[@]}" &
  echo "Browser: open the web viewer and connect to 127.0.0.1 (ws ${WS_BIND})"
fi

echo "Host running. Ctrl+C to stop."
wait
EOF
chmod +x "$STAGE/share-screen.sh"

cat > "$STAGE/README.txt" <<EOF
LuminaFlex host bundle
======================

Quick share (LAN):
  ./share-screen.sh

With browser forward-secret path:
  DEVICE_PASSWORD='your-secret' ./share-screen.sh

Then open the Lumina web viewer (or packaged app) and connect to this machine.

Full desktop app (viewer + host UI):
  See installer artifacts from Gradle packageDmg / packageMsi / packageDeb.
EOF

echo "==> Staged CLI host bundle at $STAGE"

if [[ "${SKIP_GRADLE:-0}" == "1" ]]; then
  echo "SKIP_GRADLE=1 — done (CLI bundle only)"
  exit 0
fi

echo "==> Build native library for desktop engine"
if [[ -x scripts/build-rust.sh ]]; then
  ./scripts/build-rust.sh release || ./scripts/build-rust.sh || true
fi

echo "==> Compose desktop native distribution"
case "$OS" in
  darwin*)
    ./gradlew :app:desktop:packageDmg --no-daemon
    echo "==> Copy DMG artifacts"
    find app/desktop/build/compose/binaries -name '*.dmg' -print -exec cp -f {} "$DIST/" \;
    ;;
  linux*)
    ./gradlew :app:desktop:packageDeb --no-daemon || \
      ./gradlew :app:desktop:packageDistributionForCurrentOS --no-daemon || true
    find app/desktop/build/compose/binaries -type f \( -name '*.deb' -o -name '*.raw' \) \
      -print -exec cp -f {} "$DIST/" \; || true
    ;;
  mingo* | msys* | cygwin* | windows*)
    ./gradlew :app:desktop:packageMsi --no-daemon || true
    find app/desktop/build/compose/binaries -name '*.msi' -print -exec cp -f {} "$DIST/" \; || true
    ;;
  *)
    echo "Unknown OS $OS — CLI bundle only"
    ;;
esac

# Also run legacy rust-only release stager when present
if [[ -x scripts/build-release.sh ]]; then
  echo "==> Stage rust release binaries (build-release.sh)"
  ./scripts/build-release.sh || true
fi

echo ""
echo "Artifacts in $DIST:"
ls -la "$DIST" | sed -n '1,40p'
echo "package-desktop OK"
