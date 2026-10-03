#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TOOLCHAIN="${LUMINA_MIRI_TOOLCHAIN:-nightly-2026-09-13}"
MODE="${1:-all}"
case "$MODE" in all|--core-only|--pixels-only) ;; *) echo "Usage: $0 [--core-only|--pixels-only]" >&2; exit 2 ;; esac

# Keep isolation, provenance, alias, race and leak checks enabled. Each seed
# exercises another schedule; these bounded tests do not need live devices.
export MIRIFLAGS="-Zmiri-strict-provenance -Zmiri-many-seeds=0..8"
if [[ "$MODE" != "--pixels-only" ]]; then
    for module in frame_layout viewer_lifecycle encoder_state stream_settings protocol; do
        cargo "+$TOOLCHAIN" miri test --locked --manifest-path "$ROOT/rust/Cargo.toml" \
            -p lumina-core --lib "$module::tests"
    done
fi
if [[ "$MODE" != "--core-only" ]]; then
    cargo "+$TOOLCHAIN" miri test --locked --manifest-path "$ROOT/rust/Cargo.toml" \
        -p lumina-encode --no-default-features --test pixel_safety
fi
