#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FIXTURE="$(mktemp -d "${TMPDIR:-/tmp}/lumina-artifact-identity.XXXXXX")"
MANIFEST_A="${FIXTURE}.a.json"
MANIFEST_B="${FIXTURE}.b.json"
trap 'rm -rf "$FIXTURE" "$MANIFEST_A" "$MANIFEST_B"' EXIT

mkdir -p \
  "$FIXTURE/dist" \
  "$FIXTURE/gradle/wrapper" \
  "$FIXTURE/scripts" \
  "$FIXTURE/rust/lumina-ffi" \
  "$FIXTURE/shared/engine/generated/uniffi" \
  "$FIXTURE/shared/engine/src/androidMain/jniLibs/arm64-v8a" \
  "$FIXTURE/shared/engine/lumina-ffi-ios/Sources" \
  "$FIXTURE/shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework/ios-arm64/Headers" \
  "$FIXTURE/shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework/ios-arm64-simulator/Headers"
printf '%s\n' 'distributionUrl=https\://services.gradle.org/distributions/gradle-9.6.1-bin.zip' \
  > "$FIXTURE/gradle/wrapper/gradle-wrapper.properties"
printf '%s\n' '[workspace]' > "$FIXTURE/rust/Cargo.toml"
printf '%s\n' '[package]' > "$FIXTURE/rust/lumina-ffi/Cargo.toml"
printf '%s\n' 'generator' > "$FIXTURE/scripts/build-rust.sh"
printf '%s\n' 'bindgen' > "$FIXTURE/scripts/bindgen-kotlin.sh"
printf '%s\n' 'lock' > "$FIXTURE/rust/Cargo.lock"
printf '%s\n' 'generated-binding' > "$FIXTURE/shared/engine/generated/uniffi/bindings.kt"
printf '%s\n' 'native-arm64' > "$FIXTURE/shared/engine/src/androidMain/jniLibs/arm64-v8a/liblumina_ffi.so"
printf '%s\n' 'ffi_lumina_ffi_uniffi_contract_version' > "$FIXTURE/shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework/ios-arm64/liblumina_ffi.a"
printf '%s\n' 'ffi_lumina_ffi_uniffi_contract_version' > "$FIXTURE/shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework/ios-arm64-simulator/liblumina_ffi.a"
for name in LuminaSunshineStream.swift lumina_ffi.swift lumina_ffiFFI.h lumina_ffiFFI.modulemap; do
  printf '%s\n' "$name" > "$FIXTURE/shared/engine/lumina-ffi-ios/Sources/$name"
  cp -f "$FIXTURE/shared/engine/lumina-ffi-ios/Sources/$name" \
    "$FIXTURE/shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework/ios-arm64/Headers/$name"
  cp -f "$FIXTURE/shared/engine/lumina-ffi-ios/Sources/$name" \
    "$FIXTURE/shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework/ios-arm64-simulator/Headers/$name"
done
cat > "$FIXTURE/shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework/Info.plist" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict><key>AvailableLibraries</key><array>
<dict><key>LibraryIdentifier</key><string>ios-arm64</string><key>SupportedArchitectures</key><array><string>arm64</string></array><key>SupportedPlatform</key><string>ios</string></dict>
<dict><key>LibraryIdentifier</key><string>ios-arm64-simulator</string><key>SupportedArchitectures</key><array><string>arm64</string></array><key>SupportedPlatform</key><string>ios</string><key>SupportedPlatformVariant</key><string>simulator</string></dict>
</array></dict></plist>
EOF
printf '%s\n' 'package' > "$FIXTURE/dist/example.tar.gz"

git -C "$FIXTURE" init -q
git -C "$FIXTURE" config user.email test@example.invalid
git -C "$FIXTURE" config user.name 'Artifact Identity Test'
git -C "$FIXTURE" add .
git -C "$FIXTURE" commit -qm 'fixture'

"$ROOT/scripts/artifact-identity.sh" \
  --root "$FIXTURE" \
  --output "$MANIFEST_A" \
  --artifact package="$FIXTURE/dist/example.tar.gz"
"$ROOT/scripts/artifact-identity.sh" \
  --root "$FIXTURE" \
  --output "$MANIFEST_B" \
  --artifact package="$FIXTURE/dist/example.tar.gz"
cmp -s "$MANIFEST_A" "$MANIFEST_B"

python3 - "$MANIFEST_A" <<'PY'
import hashlib
import json
import sys

manifest = json.load(open(sys.argv[1], encoding="utf-8"))
assert manifest["schema"] == "luminaflex.artifact-identity/v1"
assert manifest["collection"]["mode"] == "local-filesystem-observation-only"
assert manifest["collection"]["build_status"] == "not-recorded"
assert len(manifest["source"]["commit"]) == 40
assert manifest["toolchain"]["gradle"]["version"] == "9.6.1"
assert manifest["toolchain"]["cargo"]["version"].startswith("cargo ")
artifact = manifest["artifacts"][0]
assert artifact["name"] == "package"
assert artifact["sha256"] == hashlib.sha256(b"package\n").hexdigest()
abi = manifest["identity"]["abi"]["files"]
assert abi[0]["abi"] == "arm64-v8a"
assert abi[0]["sha256"] == hashlib.sha256(b"native-arm64\n").hexdigest()
generation = manifest["identity"]["generation"]
assert generation["status"] == "present"
assert generation["output_sha256"]
assert generation["sha256"]
ios = manifest["identity"]["ios"]
assert ios["status"] == "aligned"
assert ios["source"]["sha256"]
assert ios["xcframework"]["slices"]["ios-arm64"]["contract_symbol_present"]
assert all(not item["path"].startswith("/") for item in manifest["artifacts"])
PY

echo "artifact identity test OK"
