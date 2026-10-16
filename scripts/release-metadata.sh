#!/usr/bin/env bash
# Collect and validate the version contract used by local platform packaging.
#
# This script is observation-only unless --output is supplied. It does not
# build, sign, install, or contact a package registry.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUTPUT=""
CHECK=0
VERSION_ONLY=0

usage() {
  cat <<'EOF'
Usage: scripts/release-metadata.sh [--root DIR] [--output FILE] [--check] [--version-only]

The generated JSON is the local release metadata contract. It compares the
Gradle, Rust, Android, iOS podspec, and web-extension version sources and fails
on drift.
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --root) ROOT="$(cd "${2:?--root requires a directory}" && pwd)"; shift ;;
    --output) OUTPUT="${2:?--output requires a file}"; shift ;;
    --check) CHECK=1 ;;
    --version-only) VERSION_ONLY=1 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

python3 - "$ROOT" "$OUTPUT" "$CHECK" "$VERSION_ONLY" <<'PY'
import json
import re
import sys
from pathlib import Path

root = Path(sys.argv[1]).resolve()
output = sys.argv[2]
check = sys.argv[3] == "1"
version_only = sys.argv[4] == "1"


def read(relative):
    path = root / relative
    if not path.is_file():
        raise SystemExit(f"FAIL: missing version source: {relative}")
    return path.read_text(encoding="utf-8")


def property_value(text, name):
    match = re.search(rf"(?m)^\s*{re.escape(name)}\s*=\s*(.+?)\s*$", text)
    if not match:
        raise SystemExit(f"FAIL: missing Gradle property: {name}")
    return match.group(1).strip().strip('"')


def cargo_workspace_version(text):
    section = re.search(r"(?ms)^\[workspace\.package\]\s*(.*?)(?=^\[|\Z)", text)
    if not section:
        raise SystemExit("FAIL: missing [workspace.package] in rust/Cargo.toml")
    match = re.search(r'(?m)^\s*version\s*=\s*"([^"]+)"\s*$', section.group(1))
    if not match:
        raise SystemExit("FAIL: missing Rust workspace version")
    return match.group(1)


def podspec_version(text, name):
    match = re.search(r"(?m)^\s*(?:s|spec)\.version\s*=\s*['\"]([^'\"]+)['\"]", text)
    if not match:
        raise SystemExit(f"FAIL: missing CocoaPods version for {name}")
    return match.group(1)


def normalized(version):
    match = re.fullmatch(r"(\d+\.\d+\.\d+)(?:[-+].*)?", version)
    if not match:
        raise SystemExit(f"FAIL: unsupported semantic version: {version}")
    return match.group(1)


gradle = read("gradle.properties")
gradle_version = property_value(gradle, "lumina.version")
version_code = int(property_value(gradle, "lumina.versionCode"))
artifact_version = normalized(gradle_version)

rust_version = cargo_workspace_version(read("rust/Cargo.toml"))
ios_ffi_pod_version = podspec_version(read("shared/engine/lumina-ffi-ios/LuminaFfi.podspec"), "LuminaFfi")
ios_engine_pod_version = podspec_version(read("shared/engine/LuminaEngine.podspec"), "LuminaEngine")
extension = json.loads(read("app/web/extension/manifest.json"))
extension_version = extension.get("version")
if not isinstance(extension_version, str):
    raise SystemExit("FAIL: web extension manifest has no string version")

android_text = read("app/android/build.gradle.kts")
dynamic_android_version = re.search(
    r'versionName\s*=\s*providers\.gradleProperty\("lumina\.version"\)\s*\.get\(\)\s*\.removeSuffix\("-SNAPSHOT"\)',
    android_text,
)
if dynamic_android_version:
    android_version = artifact_version
elif match := re.search(r'(?m)^\s*versionName\s*=\s*"([^"]+)"\s*$', android_text):
    android_version = match.group(1)
else:
    raise SystemExit("FAIL: Android build has no readable versionName")

def yaml_scalar(text, key):
    match = re.search(rf"(?m)^\s*{re.escape(key)}:\s*['\"]?([^'\"\n#]+?)['\"]?\s*(?:#.*)?$", text)
    return match.group(1) if match else None


# The iOS app shell takes its bundle versions from gradle.properties through
# build settings that scripts/build-ios-app.sh fills in. Fail if project.yml
# hard-codes a different version instead.
ios_project = root / "app/ios/native/project.yml"
if ios_project.is_file():
    ios_text = ios_project.read_text(encoding="utf-8")
    ios_expected = {
        "CFBundleShortVersionString": ("$(MARKETING_VERSION)", artifact_version),
        "CFBundleVersion": ("$(CURRENT_PROJECT_VERSION)", str(version_code)),
        "MARKETING_VERSION": ("${LUMINA_MARKETING_VERSION}", artifact_version),
        "CURRENT_PROJECT_VERSION": ("${LUMINA_BUILD_NUMBER}", str(version_code)),
    }
    for key, accepted in ios_expected.items():
        value = yaml_scalar(ios_text, key)
        if value not in accepted:
            raise SystemExit(
                f"FAIL: app/ios/native/project.yml {key}={value!r}; expected one of {list(accepted)!r}"
            )

versions = {
    "gradle": gradle_version,
    "rust_workspace": rust_version,
    "android": android_version,
    "ios_ffi_pod": ios_ffi_pod_version,
    "ios_engine_pod": ios_engine_pod_version,
    "web_extension": extension_version,
}
drift = {name: value for name, value in versions.items() if normalized(value) != artifact_version}
if drift:
    details = ", ".join(f"{name}={value!r}" for name, value in versions.items())
    raise SystemExit(f"FAIL: release version drift ({details}); expected {artifact_version!r}")

metadata = {
    "schema": "lumina.release-metadata/v1",
    "product": "Lumina",
    "version": artifact_version,
    "source_version": gradle_version,
    "version_sources": versions,
    "packaging": {
        "android": {
            "application_id": "com.lumina.app",
            "version_code": version_code,
            "version_name": artifact_version,
        },
        "desktop": {
            "package_name": "Lumina",
            "bundle_id": "com.lumina.desktop",
            "package_version": artifact_version,
        },
        "web_extension": {
            "manifest_version": 3,
            "version": artifact_version,
        },
        "ios": {
            "bundle_id": "com.lumina.ios",
            "framework_name": "Lumina",
            "deployment_target": property_value(gradle, "lumina.ios.deploymentTarget"),
            "ffi_pod": {
                "name": "LuminaFfi",
                "version": artifact_version,
            },
            "engine_pod": {
                "name": "LuminaEngine",
                "version": artifact_version,
            },
        },
        "host_agent": {
            "binary_name": "lumina-host-agent",
            "install_channel": "per-user-systemd-user",
        },
    },
    "local_validation": {
        "version_sources_agree": True,
        "signing": "unknown",
        "ci": "unknown",
        "physical_devices": "unknown",
        "off_site_network": "unknown",
    },
}

if version_only:
    print(artifact_version)
    raise SystemExit(0)

payload = json.dumps(metadata, indent=2, sort_keys=True) + "\n"
if output:
    destination = Path(output)
    if not destination.is_absolute():
        destination = root / destination
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(payload, encoding="utf-8")
    print(f"release metadata: {destination}")
else:
    print(payload, end="")
if check:
    print("release metadata check OK", file=sys.stderr)
PY
