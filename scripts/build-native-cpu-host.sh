#!/usr/bin/env bash
# Stage the safe Linux native engine. No Sunshine dependency or GPU encoder.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [[ "$(uname -s)" != Linux ]]; then
  echo "Build this host on Linux." >&2
  exit 1
fi
source "$ROOT/scripts/native-build-env.sh"
LUMINA_CPU_STRIP="${LUMINA_CPU_STRIP:-strip}"
if ! command -v "$LUMINA_CPU_STRIP" >/dev/null 2>&1; then
  echo "Install the Linux strip tool before building the CPU host." >&2
  exit 1
fi
LUMINA_CPU_STAGE="${LUMINA_CPU_STAGE:-$ROOT/build/native-cpu}"
mkdir -p "$LUMINA_CPU_STAGE"
cargo build --manifest-path "$ROOT/rust/Cargo.toml" --locked -j2 --release -p lumina-host-agent --features linux-software-h264 --bin lumina-host-agent
"${CXX:-c++}" -std=c++17 -O2 -Wall -Wextra -Werror \
  "$ROOT/rust/lumina-host-agent/native/cpu-launch.cpp" -o "$LUMINA_CPU_STAGE/lumina-cpu-launch"
cp -f "$ROOT/rust/target/release/lumina-host-agent" "$LUMINA_CPU_STAGE/lumina-host-agent"
# Native dependencies may include DWARF even when Rust debug=false. Strip only
# the staged Linux copy, keeping Cargo's artifact and Apple build paths intact.
"$LUMINA_CPU_STRIP" --strip-debug "$LUMINA_CPU_STAGE/lumina-host-agent"
# Fails closed on kernels without Landlock ABI 5 or failed device restrictions.
"$LUMINA_CPU_STAGE/lumina-cpu-launch" "$LUMINA_CPU_STAGE/lumina-host-agent" --version
"$LUMINA_CPU_STAGE/lumina-cpu-launch" "$LUMINA_CPU_STAGE/lumina-host-agent" --probe-cpu-encoder
printf 'Native CPU host staged at %s\n' "$LUMINA_CPU_STAGE"
printf 'Launch with: %s/lumina-cpu-launch %s/lumina-host-agent [host options]\n' "$LUMINA_CPU_STAGE" "$LUMINA_CPU_STAGE"
