#!/usr/bin/env bash
# One-click desktop package: Rust host binary + Compose desktop installer.
#
# macOS:  ./scripts/package-desktop.sh        → dist/*.dmg (+ host agent in app resources when possible)
# Linux:  ./scripts/package-desktop.sh        → deb via gradle if available
# Windows:./scripts/package-desktop.sh        → msi via gradle if available
#
# Env:
#   SKIP_RUST=1     skip cargo release host build
#   SKIP_GRADLE=1   stage host agent via build-rust.sh release; skip gradle packaging
#   CODESIGN_IDENTITY  optional macOS codesign (passed through)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

DIST="${DIST:-$ROOT/dist}"
mkdir -p "$DIST"
CHECKSUMS="$DIST/SHA256SUMS"
: > "$CHECKSUMS"

OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
echo "==> Package desktop (os=${OS})"

if [[ "${SKIP_RUST:-0}" != "1" ]]; then
  echo "==> Build release workspace, native engine, and host hardware path"
  SKIP_MOBILE=1 ./scripts/build-rust.sh release
  if [[ "$OS" == "linux" ]]; then
    ./scripts/build-native-cpu-host.sh
  fi
fi

EXE_SUFFIX=""
case "$OS" in mingw*|mingo*|msys*|cygwin*|windows*) EXE_SUFFIX=".exe" ;; esac
HOST_BIN="$ROOT/rust/target/release/lumina-host-agent$EXE_SUFFIX"
if [[ "$OS" == "linux" ]]; then
  HOST_BIN="${LUMINA_CPU_STAGE:-$ROOT/build/native-cpu}/lumina-host-agent"
fi
GW_BIN="$ROOT/rust/target/release/lumina-web-gateway$EXE_SUFFIX"
if [[ ! -x "$HOST_BIN" ]]; then
  echo "FAIL: missing $HOST_BIN — run without SKIP_RUST"
  exit 1
fi

# Stage CLI host bundle (always): double-click alternative for power users.
STAGE="$DIST/lumina-host-bundle"
rm -rf "$STAGE"
mkdir -p "$STAGE/bin" "$STAGE/scripts"
cp -f "$ROOT/scripts/prepare-host-pairing.sh" "$STAGE/scripts/prepare-host-pairing.sh"
cp -f "$HOST_BIN" "$STAGE/bin/lumina-host-agent$EXE_SUFFIX"
[[ -x "$GW_BIN" ]] && cp -f "$GW_BIN" "$STAGE/bin/lumina-web-gateway$EXE_SUFFIX"
if [[ "$OS" == "linux" ]]; then
  # Every Linux quick-share entry point uses the same mandatory CPU isolation.
  cp -f "${LUMINA_CPU_STAGE:-$ROOT/build/native-cpu}/lumina-cpu-launch" "$STAGE/bin/lumina-cpu-launch"
fi

cat > "$STAGE/share-screen.sh" <<'EOF'
#!/usr/bin/env bash
# Double-click / run to share this screen on the LAN (optional web gateway).
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
export PATH="$DIR/bin:$PATH"
HOST_BIND="${HOST_BIND:-0.0.0.0:4433}"
WS_BIND="${WS_BIND:-127.0.0.1:8090}"
FPS="${FPS:-60}"
BITRATE="${BITRATE:-12000}"

cleanup() { jobs -p | xargs kill 2>/dev/null || true; }
trap cleanup EXIT INT TERM

HOST_COMMAND=(lumina-host-agent)
if [[ "$(uname -s)" == "Linux" ]]; then
  HOST_COMMAND=("$DIR/bin/lumina-cpu-launch" lumina-host-agent --codec h264 --encoder cpu)
fi
source "$DIR/scripts/prepare-host-pairing.sh"
prepare_host_pairing
echo "Import the private pairing profile in Lumina: ${PAIRING_FILE}"
echo "Starting Lumina host on ${HOST_BIND}…"
"${HOST_COMMAND[@]}" "${HOST_AUTH[@]}" --bind "$HOST_BIND" --fps "$FPS" --bitrate-kbps "$BITRATE" &
sleep 1

if [[ -x "$DIR/bin/lumina-web-gateway" || -x "$DIR/bin/lumina-web-gateway.exe" ]]; then
  echo "Starting web gateway on ${WS_BIND}…"
  lumina-web-gateway --pairing-file "$PAIRING_FILE" --ws-bind "$WS_BIND" &
  echo "Browser gateway: ${WS_BIND} (trusted local bridge; keep its default loopback bind)."
  echo "Open the viewer URL the gateway prints; it carries a per-run access token."
fi

echo "Host running. Ctrl+C to stop."
wait
EOF
chmod +x "$STAGE/share-screen.sh"

cat > "$STAGE/README.txt" <<EOF
Lumina host bundle
======================

Quick share (LAN):
  ./share-screen.sh
  First run saves a private pairing profile at ~/.lumina/quick-share/pairing.lumina.
  Import that file in Lumina on your viewing device using a trusted transfer.
  It contains access credentials; share it only with the person you authorize.
  The host identity and grant remain stable across restarts.

If the LAN address cannot be detected:
  ADVERTISE_ADDRESS=192.168.1.20:4433 ./share-screen.sh

Browser gateway:
  The optional local gateway reads the same pairing file and pins its host
  certificate. It listens on 127.0.0.1:8090 by default. Remote web gateway
  access requires a configured access token and an explicitly allowed origin.
  The gateway machine is trusted: it decrypts the stream for the browser.

Full desktop app (viewer + host UI):
  See installer artifacts from Gradle packageDmg / packageMsi / packageDeb.
EOF

echo "==> Staged CLI host bundle at $STAGE"

record_checksum() {
  local artifact="$1" digest
  if command -v sha256sum >/dev/null 2>&1; then
    digest="$(sha256sum "$artifact" | awk '{print $1}')"
  elif command -v shasum >/dev/null 2>&1; then
    digest="$(shasum -a 256 "$artifact" | awk '{print $1}')"
  elif command -v openssl >/dev/null 2>&1; then
    digest="$(openssl dgst -sha256 "$artifact" | awk '{print $NF}')"
  else
    echo "FAIL: sha256sum, shasum, or openssl is required to checksum packages" >&2
    exit 1
  fi
  printf '%s  %s\n' "$digest" "$(basename "$artifact")" >> "$CHECKSUMS"
}

RELEASE_METADATA="$DIST/release-metadata.json"
./scripts/release-metadata.sh --output "$RELEASE_METADATA" --check
cp -f "$RELEASE_METADATA" "$STAGE/release-metadata.json"
record_checksum "$RELEASE_METADATA"

BUNDLE_ARCHIVE="$DIST/lumina-host-bundle-${OS}.tar.gz"
COPYFILE_DISABLE=1 tar -czf "$BUNDLE_ARCHIVE" -C "$DIST" "$(basename "$STAGE")"
record_checksum "$BUNDLE_ARCHIVE"
IDENTITY_ARTIFACTS=(
  --artifact "release-metadata=$RELEASE_METADATA"
  --artifact "host-bundle=$BUNDLE_ARCHIVE"
)
if [[ "$OS" == "linux" ]]; then
  NATIVE_CPU_ARCHIVE="$(python3 "$ROOT/scripts/package-native-cpu-host.py" \
    --source-dir "${LUMINA_CPU_STAGE:-$ROOT/build/native-cpu}" \
    --release-metadata "$RELEASE_METADATA" --output-dir "$DIST" \
    --architecture "$(uname -m)")"
  record_checksum "$NATIVE_CPU_ARCHIVE"
  IDENTITY_ARTIFACTS+=(--artifact "native-cpu-host=$NATIVE_CPU_ARCHIVE")
fi

if [[ "${SKIP_GRADLE:-0}" == "1" ]]; then
  ./scripts/artifact-identity.sh \
    --output "$DIST/artifact-identity.json" \
    "${IDENTITY_ARTIFACTS[@]}" \
    --artifact "sha256sums=$CHECKSUMS"
  echo "SKIP_GRADLE=1 — done (CLI bundle only)"
  exit 0
fi

echo "==> Compose desktop native distribution"
case "$OS" in
  darwin*)
    PACKAGE_TASK=":app:desktop:packageDmg"
    PACKAGE_EXT="dmg"
    PACKAGE_OUTPUT_DIR="$ROOT/app/desktop/build/compose/binaries/main/dmg"
    ;;
  linux*)
    PACKAGE_TASK=":app:desktop:packageLuminaDeb"
    PACKAGE_EXT="deb"
    PACKAGE_OUTPUT_DIR="$ROOT/app/desktop/build/compose/binaries/main/deb"
    ;;
  mingw* | mingo* | msys* | cygwin* | windows*)
    PACKAGE_TASK=":app:desktop:packageLuminaMsi"
    PACKAGE_EXT="msi"
    PACKAGE_OUTPUT_DIR="$ROOT/app/desktop/build/compose/binaries/main/msi"
    ;;
  *)
    echo "FAIL: unsupported desktop packaging host: $OS" >&2
    exit 1
    ;;
esac

rm -rf "$PACKAGE_OUTPUT_DIR"
./gradlew "$PACKAGE_TASK" --no-daemon --max-workers=2

artifact_count=0
while IFS= read -r -d '' artifact; do
  artifact_size="$(wc -c < "$artifact" | tr -d '[:space:]')"
  if ((artifact_size < 1048576)); then
    echo "FAIL: package is unexpectedly small ($artifact_size bytes): $artifact" >&2
    exit 1
  fi
  destination="$DIST/$(basename "$artifact")"
  cp -f "$artifact" "$destination"
  record_checksum "$destination"
  IDENTITY_ARTIFACTS+=(--artifact "$(basename "$destination")=$destination")
  artifact_count=$((artifact_count + 1))
done < <(find "$PACKAGE_OUTPUT_DIR" -type f -name "*.${PACKAGE_EXT}" -print0)

if ((artifact_count == 0)); then
  echo "FAIL: $PACKAGE_TASK completed without producing a .${PACKAGE_EXT} in $PACKAGE_OUTPUT_DIR" >&2
  exit 1
fi

./scripts/artifact-identity.sh \
  --output "$DIST/artifact-identity.json" \
  "${IDENTITY_ARTIFACTS[@]}" \
  --artifact "sha256sums=$CHECKSUMS"

echo ""
echo "Artifacts in $DIST:"
ls -la "$DIST" | sed -n '1,40p'
echo "package-desktop OK ($artifact_count fresh .${PACKAGE_EXT} artifact(s))"
