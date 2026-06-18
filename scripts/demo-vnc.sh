#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/rust"

cargo build --release -p lumina-vnc-gateway

echo "Starting VNC gateway on ws://127.0.0.1:8091"
echo "Open http://127.0.0.1:8080/vnc.html (with relay) or serve app/web locally"
exec ./target/release/lumina-vnc-gateway --bind 0.0.0.0:8091