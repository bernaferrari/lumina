#!/usr/bin/env bash
# Real authenticated QUIC video/metadata acceptance. No remote input is sent.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
: "${LUMINA_ACCEPTANCE_HOST:?Set the address of the running moving 1080p60 fixture host}"
: "${LUMINA_ACCEPTANCE_IDENTITY_DIR:?Set the private directory containing cert.der and credential}"
case "$(uname -s)" in Linux|Darwin) ;; *) echo "Requires a Linux or macOS viewer" >&2; exit 2;; esac
for file in cert.der credential; do
  test -s "$LUMINA_ACCEPTANCE_IDENTITY_DIR/$file" || { echo "Missing private identity file: $file" >&2; exit 2; }
done
export LUMINA_ACCEPTANCE_SOAK_SECONDS="${LUMINA_ACCEPTANCE_SOAK_SECONDS:-28800}"
case "$LUMINA_ACCEPTANCE_SOAK_SECONDS" in *[!0-9]*|'') echo "Duration must be an integer" >&2; exit 2;; esac
if (( LUMINA_ACCEPTANCE_SOAK_SECONDS < 30 || LUMINA_ACCEPTANCE_SOAK_SECONDS > 86400 )); then
  echo "Duration must be between 30 and 86400 seconds" >&2; exit 2
fi
export LUMINA_ACCEPTANCE_SOAK_LOG="${LUMINA_ACCEPTANCE_SOAK_LOG:-$ROOT/build/quality/native-session-soak.jsonl}"
if [[ -z "${LUMINA_ACCEPTANCE_CLASSPATH_FILE:-}" ]]; then
  ./gradlew :shared:engine:writeNativeAcceptanceClasspath --max-workers=2
  LUMINA_ACCEPTANCE_CLASSPATH_FILE="$ROOT/shared/engine/build/native-acceptance-classpath.txt"
fi
test -s "$LUMINA_ACCEPTANCE_CLASSPATH_FILE" || { echo "Missing exported native acceptance classpath" >&2; exit 2; }
mkdir -p "$(dirname "$LUMINA_ACCEPTANCE_SOAK_LOG")"
java -cp "$(cat "$LUMINA_ACCEPTANCE_CLASSPATH_FILE")" \
  org.junit.runner.JUnitCore com.lumina.engine.protocol.NativeSoakAcceptanceTest \
  | tee "${LUMINA_ACCEPTANCE_SOAK_LOG%.jsonl}.junit.log"
# JUnit also exits successfully for assumptions/skips. Require the actual success marker.
grep -q "native_soak passed seconds=$LUMINA_ACCEPTANCE_SOAK_SECONDS " "${LUMINA_ACCEPTANCE_SOAK_LOG%.jsonl}.junit.log"
echo "Native QUIC stream acceptance completed; this does not certify TURN, relay transport or physical presentation."
