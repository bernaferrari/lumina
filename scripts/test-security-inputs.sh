#!/usr/bin/env bash
# Run the deterministic malformed-input and authorization checks without
# contacting a relay, device, or package service.
#
# Requires: the Rust toolchain and the workspace's native build dependencies
# (the same system packages as the CI Rust job). It compiles several crates,
# including lumina-ffi without default features, so it runs in the CI Rust job
# rather than the hermetic scripts/test-workflows.py gate.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

echo "==> Rust formatting"
cargo fmt --manifest-path "$ROOT/rust/Cargo.toml" --all -- --check

echo "==> Bounded core control/file parsing"
cargo test --manifest-path "$ROOT/rust/Cargo.toml" -p lumina-core --lib

echo "==> Sunshine framing, media-auth, and resource limits"
cargo test --manifest-path "$ROOT/rust/Cargo.toml" -p lumina-sunshine --lib

echo "==> Host authorization, lease expiry, and input cleanup"
cargo test --manifest-path "$ROOT/rust/Cargo.toml" -p lumina-host-agent --all-targets

echo "==> FFI stale-session and credential boundaries"
cargo test --manifest-path "$ROOT/rust/Cargo.toml" -p lumina-ffi --lib
cargo test --manifest-path "$ROOT/rust/Cargo.toml" -p lumina-ffi --no-default-features --lib

echo "security input checks passed (local deterministic suites only)"
