#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/rust"

HOST_ADDR="${HOST_ADDR:-127.0.0.1:4433}"
CERT_PATH="${CERT_PATH:-$ROOT/config/host-cert.der}"
FPS="${FPS:-30}"

echo "==> Building M2 demo binaries..."
cargo build --release -p lumina-host-agent -p lumina-viewer

HOST_BIN="$ROOT/rust/target/release/lumina-host-agent"
VIEWER_BIN="$ROOT/rust/target/release/lumina-viewer"

echo "==> Starting host agent on $HOST_ADDR ($FPS fps)..."
RUST_LOG=lumina=info "$HOST_BIN" --bind "$HOST_ADDR" --fps "$FPS" --cert-out "$CERT_PATH" &
HOST_PID=$!
trap 'kill $HOST_PID 2>/dev/null || true' EXIT

sleep 2

echo "==> Starting viewer (QUIC + AV1 decode)..."
RUST_LOG=lumina=info "$VIEWER_BIN" --host "$HOST_ADDR" --cert "$CERT_PATH"