#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FIXTURE="$(mktemp -d "${TMPDIR:-/tmp}/lumina-release-metadata.XXXXXX")"
MANIFEST_A="$FIXTURE/a.json"
MANIFEST_B="$FIXTURE/b.json"
trap 'rm -rf "$FIXTURE"' EXIT

mkdir -p "$FIXTURE/rust" "$FIXTURE/app/android" "$FIXTURE/app/web/extension"
cat > "$FIXTURE/gradle.properties" <<'EOF'
lumina.version=2.4.0-SNAPSHOT
lumina.versionCode=20400
EOF
cat > "$FIXTURE/rust/Cargo.toml" <<'EOF'
[workspace.package]
version = "2.4.0"
EOF
cat > "$FIXTURE/app/android/build.gradle.kts" <<'EOF'
android {
    defaultConfig {
        versionCode = providers.gradleProperty("lumina.versionCode").get().toInt()
        versionName = providers.gradleProperty("lumina.version").get().removeSuffix("-SNAPSHOT")
    }
}
EOF
cat > "$FIXTURE/app/web/extension/manifest.json" <<'EOF'
{"manifest_version":3,"version":"2.4.0"}
EOF

"$ROOT/scripts/release-metadata.sh" --root "$FIXTURE" --output "$MANIFEST_A" --check
"$ROOT/scripts/release-metadata.sh" --root "$FIXTURE" --output "$MANIFEST_B" --check
cmp -s "$MANIFEST_A" "$MANIFEST_B"

python3 - "$MANIFEST_A" <<'PY'
import json
import sys

manifest = json.load(open(sys.argv[1], encoding="utf-8"))
assert manifest["schema"] == "luminaflex.release-metadata/v1"
assert manifest["version"] == "2.4.0"
assert manifest["source_version"] == "2.4.0-SNAPSHOT"
assert manifest["packaging"]["android"]["version_code"] == 20400
assert manifest["local_validation"]["signing"] == "unknown"
PY

sed -i.bak 's/version = "2.4.0"/version = "2.4.1"/' "$FIXTURE/rust/Cargo.toml"
if "$ROOT/scripts/release-metadata.sh" --root "$FIXTURE" >/dev/null 2>&1; then
  echo "FAIL: version drift was accepted" >&2
  exit 1
fi

echo "release metadata checks passed"
