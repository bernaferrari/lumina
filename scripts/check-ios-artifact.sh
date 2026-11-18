#!/usr/bin/env bash
# Verify that the local iOS Swift source, generated UniFFI binding, and
# XCFramework slices describe the same native artifact. This is observation
# only: it never builds, signs, installs, or contacts a package service.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SOURCE_DIR=""
XCFRAMEWORK=""

usage() {
  cat <<'EOF'
Usage: scripts/check-ios-artifact.sh [--root DIR] [--source-dir DIR] [--xcframework DIR]

Checks the two supported arm64 iOS slices, copied Swift/header inputs, and the
UniFFI contract symbol. A stale or missing artifact fails with a regeneration
message; no physical-device, signing, or external-artifact claim is made.
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --root) ROOT="$(cd "${2:?--root requires a directory}" && pwd)"; shift ;;
    --source-dir) SOURCE_DIR="${2:?--source-dir requires a directory}"; shift ;;
    --xcframework) XCFRAMEWORK="${2:?--xcframework requires a directory}"; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

SOURCE_DIR="${SOURCE_DIR:-$ROOT/shared/engine/lumina-ffi-ios/Sources}"
XCFRAMEWORK="${XCFRAMEWORK:-$ROOT/shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework}"

python3 - "$ROOT" "$SOURCE_DIR" "$XCFRAMEWORK" <<'PY'
import hashlib
import plistlib
import os
import subprocess
import sys
from pathlib import Path


root_arg, source_arg, xcframework_arg = sys.argv[1:]
root = Path(root_arg)
properties = dict(line.split("=", 1) for line in (root / "gradle.properties").read_text().splitlines() if "=" in line and not line.startswith("#"))
revision = os.environ.get("LUMINA_SOURCE_REVISION") or subprocess.check_output([sys.executable, str(root / "scripts/native-source-identity.py"), str(root)], text=True).strip()
build_id = os.environ.get("LUMINA_BUILD_ID") or properties["lumina.version"].removesuffix("-SNAPSHOT")
abi = os.environ.get("LUMINA_ABI_ID") or properties["lumina.nativeAbi"]
expected_stamp = f"lumina-native-identity/v1|{revision}|{build_id}|{abi}\0".encode()
source_dir = Path(source_arg).resolve()
xcframework = Path(xcframework_arg).resolve()


def fail(message):
    raise SystemExit(
        "FAIL: iOS native binding is stale or incomplete: "
        f"{message}. Regenerate with scripts/build-rust-mobile.sh release."
    )


if not source_dir.is_dir():
    fail(f"missing Swift/UniFFI source directory {source_dir}")
if not xcframework.is_dir():
    fail(f"missing XCFramework {xcframework}")

source_files = sorted(
    path for path in source_dir.iterdir()
    if path.is_file() and path.suffix in {".swift", ".h", ".modulemap"}
)
if not source_files:
    fail(f"no iOS source inputs found under {source_dir}")

try:
    info = plistlib.loads((xcframework / "Info.plist").read_bytes())
except (OSError, plistlib.InvalidFileException, ValueError) as error:
    fail(f"invalid XCFramework Info.plist ({error})")

libraries = {
    item.get("LibraryIdentifier"): item
    for item in info.get("AvailableLibraries", [])
    if item.get("LibraryIdentifier")
}
required_slices = {
    "ios-arm64": None,
    "ios-arm64-simulator": "simulator",
}
for identifier, variant in required_slices.items():
    item = libraries.get(identifier)
    if item is None:
        fail(f"missing required slice {identifier}")
    if item.get("SupportedPlatform") != "ios":
        fail(f"slice {identifier} is not marked for iOS")
    if item.get("SupportedPlatformVariant") != variant:
        if variant is None and "SupportedPlatformVariant" not in item:
            pass
        else:
            fail(f"slice {identifier} has the wrong platform variant")
    if "arm64" not in item.get("SupportedArchitectures", []):
        fail(f"slice {identifier} does not advertise arm64")


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


source_by_name = {path.name: path for path in source_files}
binding = source_by_name.get("lumina_ffi.swift")
if binding is None:
    fail("missing generated binding lumina_ffi.swift")
binding_digest = sha256(binding)

for identifier in required_slices:
    slice_dir = xcframework / identifier
    binary = slice_dir / "liblumina_ffi.a"
    if not binary.is_file():
        fail(f"missing static library for {identifier}")
    binary_bytes = binary.read_bytes()
    if expected_stamp not in binary_bytes:
        fail(f"static library for {identifier} has a stale source/build/ABI identity")
    if b"ffi_lumina_ffi_uniffi_contract_version" not in binary_bytes:
        fail(f"static library for {identifier} has no UniFFI contract symbol")

    headers_dir = slice_dir / "Headers"
    if not headers_dir.is_dir():
        fail(f"missing Headers directory for {identifier}")
    artifact_by_name = {
        path.name: path for path in headers_dir.iterdir() if path.is_file()
    }
    if set(artifact_by_name) != set(source_by_name):
        missing = sorted(set(source_by_name) - set(artifact_by_name))
        extra = sorted(set(artifact_by_name) - set(source_by_name))
        details = []
        if missing:
            details.append(f"missing={','.join(missing)}")
        if extra:
            details.append(f"extra={','.join(extra)}")
        fail(f"{identifier} header set differs ({'; '.join(details)})")
    for name, source_path in source_by_name.items():
        artifact_path = artifact_by_name[name]
        if source_path.read_bytes() != artifact_path.read_bytes():
            fail(f"{identifier}/Headers/{name} does not match Sources/{name}")

print("iOS artifact check OK")
print(f"  source inputs: {len(source_files)}")
print(f"  generated binding sha256: {binding_digest}")
print("  slices: ios-arm64, ios-arm64-simulator")
print("  scope: local source/header/static-library consistency only")
PY
