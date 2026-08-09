#!/usr/bin/env bash
# Produce truthful runtime encoder evidence for the current machine.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

OUT_JSON="${OUT_JSON:-build/quality/codecs.json}"
FEATURES=()
case "$(uname -s)" in
  Darwin) FEATURES=(--features videotoolbox) ;;
  Linux) FEATURES=(--features vaapi-encode) ;;
  MINGW*|MSYS*|CYGWIN*) FEATURES=(--features windows-mf) ;;
esac

echo "==> Probe compiled and runtime encoder readiness"
OUT_JSON="$OUT_JSON" cargo run \
  --manifest-path rust/Cargo.toml \
  --release \
  -p lumina-encode \
  "${FEATURES[@]}" \
  --example codec_probe

echo "codec-readiness OK — $OUT_JSON"
