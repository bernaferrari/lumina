#!/usr/bin/env bash
# Build a privacy-safe diagnostics bundle from an explicit allowlist.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUTPUT="${OUTPUT:-build/support/lumina-diagnostics-${STAMP}.tar.gz}"
MANIFEST="${MANIFEST:-build/quality/support-bundle.json}"
STAGING="$(mktemp -d "${TMPDIR:-/tmp}/lumina-support.XXXXXX")"
trap 'rm -rf "$STAGING"' EXIT

mkdir -p "$STAGING/evidence" "$(dirname "$OUTPUT")" "$(dirname "$MANIFEST")"

COMMIT="$(git rev-parse HEAD 2>/dev/null || printf 'unknown')"
VERSION="$(git describe --tags --always 2>/dev/null || printf 'unknown')"
KERNEL="$(uname -srm)"

python3 - "$STAGING/system.json" "$VERSION" "$COMMIT" "$(uname -s)" "$(uname -m)" "$KERNEL" "$STAMP" <<'PY'
import json
import sys
from pathlib import Path

destination, version, commit, os_name, architecture, kernel, captured_at = sys.argv[1:]
Path(destination).write_text(json.dumps({
    "schema": 1,
    "product": "LuminaFlex",
    "version": version,
    "commit": commit,
    "os": os_name,
    "architecture": architecture,
    "kernel": kernel,
    "captured_at_utc": captured_at,
}, indent=2, sort_keys=True) + "\n", encoding="utf-8")
PY

INCLUDED=()
for evidence in latency.json reconnect.json codecs.json engineering-gates.json; do
  if [[ -f "build/quality/$evidence" ]]; then
    cp -f "build/quality/$evidence" "$STAGING/evidence/$evidence"
    INCLUDED+=("$evidence")
  fi
done

# These are local identity/evidence records, not a claim that signing, CI,
# physical devices, or public-network acceptance occurred.
for metadata in dist/release-metadata.json dist/artifact-identity.json docs/CAPABILITY_EVIDENCE.json; do
  if [[ -f "$metadata" ]]; then
    cp -f "$metadata" "$STAGING/evidence/$(basename "$metadata")"
    INCLUDED+=("$(basename "$metadata")")
  fi
done

RUNTIME_HEALTH="${LUMINA_RUNTIME_HEALTH_FILE:-}"
if [[ -z "$RUNTIME_HEALTH" ]]; then
  case "$(uname -s)" in
    Darwin|Linux) RUNTIME_HEALTH="${HOME}/.luminaflex/runtime-health.json" ;;
  esac
fi
if [[ -n "$RUNTIME_HEALTH" && -f "$RUNTIME_HEALTH" ]]; then
  node - "$RUNTIME_HEALTH" "$STAGING/evidence/runtime-health.json" <<'NODE'
const fs = require('node:fs');
const [source, destination] = process.argv.slice(2);
const health = JSON.parse(fs.readFileSync(source, 'utf8'));
const keys = Object.keys(health).sort();
const allowed = [
  'cleanShutdowns', 'crashes', 'currentRunClean', 'lastCleanShutdownUtc',
  'lastCrashCategory', 'lastCrashUtc', 'lastLaunchUtc', 'launches',
  'platform', 'product', 'schema',
].sort();
if (keys.length !== allowed.length || keys.some((key, index) => key !== allowed[index])) {
  throw new Error(`runtime health has non-allowlisted fields: ${keys.join(', ')}`);
}
if (health.schema !== 1 || health.product !== 'LuminaFlex') {
  throw new Error('runtime health schema/product mismatch');
}
fs.writeFileSync(destination, `${JSON.stringify(health, null, 2)}\n`);
NODE
  INCLUDED+=("runtime-health.json")
fi

cat > "$STAGING/PRIVACY.txt" <<'EOF'
This bundle is allowlist-only. It contains product/build metadata and generated
quality measurements and local release/capability identity records. It does not collect application logs, environment
variables, credentials, device names, account identifiers, IP addresses,
hostnames, clipboard contents, remote endpoints, screenshots, or user files.
If available, runtime-health.json contains only aggregate launch, clean-shutdown,
and crash counts, timestamps, platform, and a sanitized exception class category.
EOF

tar -czf "$OUTPUT" -C "$STAGING" .

INCLUDED_JSON=""
for item in "${INCLUDED[@]}"; do
  if [[ -n "$INCLUDED_JSON" ]]; then INCLUDED_JSON+=", "; fi
  INCLUDED_JSON+="\"$item\""
done
cat > "$MANIFEST" <<EOF
{
  "schema": 1,
  "status": "ready",
  "privacy_model": "explicit_allowlist",
  "included_evidence": [$INCLUDED_JSON],
  "excluded": ["logs", "environment", "credentials", "account_ids", "ip_addresses", "hostnames", "clipboard", "screenshots", "user_files"],
  "archive": "$OUTPUT"
}
EOF

echo "support-bundle OK — $OUTPUT"
echo "manifest — $MANIFEST"
