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

cat > "$STAGING/system.json" <<EOF
{
  "schema": 1,
  "product": "LuminaFlex",
  "version": "$VERSION",
  "commit": "$COMMIT",
  "os": "$(uname -s)",
  "architecture": "$(uname -m)",
  "kernel": "$KERNEL",
  "captured_at_utc": "$STAMP"
}
EOF

INCLUDED=()
for evidence in latency.json reconnect.json codecs.json engineering-gates.json; do
  if [[ -f "build/quality/$evidence" ]]; then
    cp -f "build/quality/$evidence" "$STAGING/evidence/$evidence"
    INCLUDED+=("$evidence")
  fi
done

cat > "$STAGING/PRIVACY.txt" <<'EOF'
This bundle is allowlist-only. It contains product/build metadata and generated
quality measurements. It does not collect application logs, environment
variables, credentials, device names, account identifiers, IP addresses,
hostnames, clipboard contents, remote endpoints, screenshots, or user files.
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
