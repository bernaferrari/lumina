#!/usr/bin/env bash
# Compatibility entry point. This checks relay health, not sustained streaming.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
echo "wan-soak.sh is a relay health smoke test; use native-session-soak.sh for a live stream."
exec bash "$ROOT/scripts/relay-health-smoke.sh" "$@"
