#!/usr/bin/env bash
# LAN MoQT smoke checklist — host publisher + viewer subscriber (cloudflare/moq-rs).
# Prerequisites: moq-relay-ietf listening (see rust/lumina-moq/README.md).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

MOQ_RELAY_URL="${MOQ_RELAY_URL:-https://127.0.0.1:4443/}"
HOST_BIND="${HOST_BIND:-0.0.0.0:4433}"
CERT_PATH="${CERT_PATH:-config/host-cert.der}"

echo "==> MoQT smoke (manual viewer step required)"
echo "    Relay URL:  ${MOQ_RELAY_URL}"
echo "    Host QUIC:  ${HOST_BIND}"
echo "    Host cert:  ${CERT_PATH}"
echo ""
echo "1. Start MoQT relay on port 4443 (e.g. cloudflare/moq-rs moq-relay-ietf)."
echo "2. This script starts lumina-host-agent with --moq-relay."
echo "3. Desktop viewer: Settings → Transport → Media over QUIC (beta)."
echo "4. Connect to host LAN IP (QUIC discovery/cert as usual); video via MoQT."
echo "   Control/input still use QUIC — MOQ path is video-only today."
echo ""

if ! cargo build --release -p lumina-host-agent --manifest-path rust/Cargo.toml 2>/dev/null; then
  cargo build -p lumina-host-agent --manifest-path rust/Cargo.toml
  HOST_BIN="rust/target/debug/lumina-host-agent"
else
  HOST_BIN="rust/target/release/lumina-host-agent"
fi

echo "==> Starting host (Ctrl+C to stop)"
exec "$HOST_BIN" \
  --bind "$HOST_BIND" \
  --cert-out "$CERT_PATH" \
  --moq-relay "$MOQ_RELAY_URL"