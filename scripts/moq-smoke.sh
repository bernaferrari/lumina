#!/usr/bin/env bash
# LAN MoQT smoke — relay + host publisher; viewer step is manual (desktop app).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

WITH_RELAY="${WITH_RELAY:-1}"
MOQ_RELAY_URL="${MOQ_RELAY_URL:-https://127.0.0.1:4443/}"
HOST_BIND="${HOST_BIND:-0.0.0.0:4433}"
CERT_PATH="${CERT_PATH:-config/host-cert.der}"
HOST_ID="${HOST_ID:-$(hostname -s 2>/dev/null || hostname)}"

if [[ "$WITH_RELAY" == "1" ]]; then
  echo "==> MoQT relay"
  chmod +x scripts/start-moq-relay.sh
  ./scripts/start-moq-relay.sh
fi

echo ""
echo "==> MoQT smoke checklist"
echo "    Relay:      ${MOQ_RELAY_URL}"
echo "    Host QUIC:  ${HOST_BIND} (control + optional QUIC video)"
echo "    Cert:       ${CERT_PATH}"
echo ""
echo "Viewer (manual):"
echo "  1. Settings → Transport → MOQ"
echo "  2. Connect to host LAN IP:${HOST_BIND##*:} (trust cert on first connect)"
echo "  3. Expect: video via MoQT; mouse/keyboard via QUIC side channel"
echo "  4. Record row 7 in docs/CRD_SMOKE.md"
echo ""

echo "==> Building lumina-host-agent"
if cargo build --release -p lumina-host-agent --manifest-path rust/Cargo.toml 2>/dev/null; then
  HOST_BIN="rust/target/release/lumina-host-agent"
else
  cargo build -p lumina-host-agent --manifest-path rust/Cargo.toml
  HOST_BIN="rust/target/debug/lumina-host-agent"
fi

LAN_IP="$(ipconfig getifaddr en0 2>/dev/null || hostname -I 2>/dev/null | awk '{print $1}' || echo "127.0.0.1")"
echo "==> Starting host (id=${HOST_ID}, Ctrl+C to stop)"
echo "    Viewer target: ${LAN_IP}:${HOST_BIND##*:}"
exec "$HOST_BIN" \
  --bind "$HOST_BIND" \
  --host-id "$HOST_ID" \
  --cert-out "$CERT_PATH" \
  --moq-relay "$MOQ_RELAY_URL"