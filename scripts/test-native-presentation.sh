#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUTPUT="$(mktemp -d "${TMPDIR:-/tmp}/lumina-presentation.XXXXXX")"
trap 'rm -rf "$OUTPUT"' EXIT
xcrun clang -fobjc-arc \
  "$ROOT/rust/lumina-decode/native/lumina_present.m" \
  "$ROOT/rust/lumina-decode/native/tests/presentation_mailbox.m" \
  -framework AppKit -framework AVFoundation -framework CoreVideo \
  -framework CoreMedia -framework QuartzCore -o "$OUTPUT/presentation-test"
"$OUTPUT/presentation-test"
echo 'Verified bounded presentation while the main thread is blocked'
