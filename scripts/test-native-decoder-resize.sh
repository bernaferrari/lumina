#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [[ "$(uname -s)" != Darwin ]]; then
  echo "VideoToolbox resize test requires macOS"
  exit 0
fi
LUMINA_TEST_BINARY="$(mktemp -t lumina-decoder-resize)"
trap 'rm -f "$LUMINA_TEST_BINARY"' EXIT
clang -Wall -Wextra -Werror -Wno-unused-function \
  "$ROOT/rust/lumina-decode/native/tests/decoder_resize.m" \
  -framework Foundation -framework VideoToolbox -framework CoreMedia \
  -framework CoreVideo -framework Accelerate -o "$LUMINA_TEST_BINARY"
"$LUMINA_TEST_BINARY" "$ROOT/rust/lumina-sunshine/tests/fixtures/synthetic-h264-keyframe.bin"
