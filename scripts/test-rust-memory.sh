#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# Miri is shipped with nightly only. `nightly` is the rolling toolchain; set
# LUMINA_MIRI_TOOLCHAIN to pin a date when a result has to be reproduced.
TOOLCHAIN="${LUMINA_MIRI_TOOLCHAIN:-nightly}"
MODE="${1:-all}"
case "$MODE" in all|--core-only|--pixels-only|--ffi-only|--ffi-tsan) ;; *)
    echo "Usage: $0 [--core-only|--pixels-only|--ffi-only|--ffi-tsan]" >&2; exit 2 ;; esac
if [[ "$MODE" != "--ffi-tsan" ]] && ! rustup run "$TOOLCHAIN" miri --version >/dev/null 2>&1; then
    echo "Miri is not installed for +$TOOLCHAIN. It is not part of stable Rust." >&2
    echo "rustup toolchain install $TOOLCHAIN --profile minimal --component miri" >&2
    exit 2
fi

# Keep isolation, provenance, alias, race and leak checks enabled. Each seed
# exercises another schedule; these bounded tests do not need live devices.
export MIRIFLAGS="-Zmiri-strict-provenance -Zmiri-many-seeds=0..8"
if [[ "$MODE" == "all" || "$MODE" == "--core-only" ]]; then
    for module in frame_layout viewer_lifecycle encoder_state stream_settings protocol; do
        cargo "+$TOOLCHAIN" miri test --locked --manifest-path "$ROOT/rust/Cargo.toml" \
            -p lumina-core --lib "$module::tests"
    done
fi
if [[ "$MODE" == "all" || "$MODE" == "--pixels-only" ]]; then
    cargo "+$TOOLCHAIN" miri test --locked --manifest-path "$ROOT/rust/Cargo.toml" \
        -p lumina-encode --no-default-features --test pixel_safety
fi
# The pure-Rust half of the hand-written C exports: the generation-checked
# handle registry behind `lumina_present_*` (including the ready/destroy race),
# the panic guard every export uses, and the strict input wire schema. The
# lumina-ffi crate itself links platform C/ObjC code Miri cannot interpret.
if [[ "$MODE" == "all" || "$MODE" == "--ffi-only" ]]; then
    for module in ffi_boundary input_wire; do
        cargo "+$TOOLCHAIN" miri test --locked --manifest-path "$ROOT/rust/Cargo.toml" \
            -p lumina-core --lib "$module::tests"
    done
fi
# Optional (not part of `all`: rebuilds lumina-ffi's dependency graph with
# ThreadSanitizer): race the real `lumina_present_*`/`lumina_frames_*` exports
# and the pump panic guard on the host target.
if [[ "$MODE" == "--ffi-tsan" ]]; then
    host="$(rustc "+$TOOLCHAIN" -vV | sed -n 's/^host: //p')"
    RUSTFLAGS="-Zsanitizer=thread" RUSTDOCFLAGS="-Zsanitizer=thread" \
        CARGO_TARGET_DIR="$ROOT/rust/target/tsan" \
        cargo "+$TOOLCHAIN" test --locked --manifest-path "$ROOT/rust/Cargo.toml" \
        -Zbuild-std --target "$host" -p lumina-ffi --lib -- present_c present_views pump_guard frame_c
fi
