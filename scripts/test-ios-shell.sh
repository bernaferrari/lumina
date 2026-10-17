#!/usr/bin/env bash
# Run the Swift shell's own unit tests (LuminaShellTests) on an iOS Simulator.
# Needs Xcode and XcodeGen only: no Gradle, Kotlin/Native or Rust build.
# Usage: scripts/test-ios-shell.sh [simulator-udid]
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
command -v xcodegen >/dev/null || { echo 'Install XcodeGen from its official package before testing the iOS shell.' >&2; exit 2; }

eval "$(./scripts/build-ios-app.sh --print-version-env)"
export LUMINA_MARKETING_VERSION LUMINA_BUILD_NUMBER
xcodegen generate --spec app/ios/native/project.yml --quiet

# The iPhone on the newest available iOS runtime: LuminaNavigator tests need iOS 26+
# and are skipped (not failed) on older runtimes.
DEVICE=${1:-$(xcrun simctl list devices available -j | python3 -c '
import json, re, sys
best = None
for runtime, devices in json.load(sys.stdin)["devices"].items():
    match = re.search(r"\.iOS-(\d+)-(\d+)(?:-(\d+))?$", runtime)
    if not match:
        continue
    version = tuple(int(part or 0) for part in match.groups())
    for device in devices:
        if device.get("isAvailable", True) and device["name"].startswith("iPhone"):
            key = (version, device["name"])
            if best is None or key > best[0]:
                best = (key, device["udid"])
if best is None:
    sys.exit("No available iPhone simulator; install an iOS runtime in Xcode > Settings > Components.")
print(best[1])
')}
echo "Testing on simulator $DEVICE"

xcodebuild test -project app/ios/native/LuminaIOS.xcodeproj -scheme LuminaShellTests \
  -destination "platform=iOS Simulator,id=$DEVICE" \
  -derivedDataPath "$ROOT/app/ios/build/shell-tests" CODE_SIGN_IDENTITY=- CODE_SIGNING_ALLOWED=YES
