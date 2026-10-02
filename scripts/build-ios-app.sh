#!/usr/bin/env bash
# Build a runnable iOS shell from current source; generated products stay ignored.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
PLATFORM=${1:-simulator}
case "$PLATFORM" in
  simulator) TARGET=IosSimulatorArm64; KONAN=iosSimulatorArm64; SDK=iphonesimulator; DESTINATION='generic/platform=iOS Simulator' ;;
  device) TARGET=IosArm64; KONAN=iosArm64; SDK=iphoneos; DESTINATION='generic/platform=iOS' ;;
  *) echo 'Usage: scripts/build-ios-app.sh [simulator|device]' >&2; exit 2 ;;
esac
command -v xcodegen >/dev/null || { echo 'Install XcodeGen from its official package before building the iOS app.' >&2; exit 2; }
if ! ./scripts/check-ios-artifact.sh; then
  MOBILE_SCOPE=ios ./scripts/build-rust-mobile.sh debug
fi
./gradlew ":app:ios:linkDebugFramework$TARGET" ":app:ios:assemble${TARGET}MainResources" --console=plain
STAGE="$ROOT/app/ios/build/xcodeNative"
mkdir -p "$STAGE"
# Remove previous platform slices before copying; copying into an existing
# framework would nest the bundle and could leave incompatible stale files.
rm -rf "$STAGE/Lumina.framework" "$STAGE/LuminaFfi.framework"
cp -rf "$ROOT/app/ios/build/bin/$KONAN/debugFramework/Lumina.framework" "$STAGE/Lumina.framework"
cp -rf "$ROOT/shared/engine/build/cocoapods/synthetic/ios/build/Debug-$SDK/LuminaFfi/LuminaFfi.framework" "$STAGE/LuminaFfi.framework"
rm -rf "$STAGE/compose-resources"
mkdir -p "$STAGE/compose-resources"
cp -rf "$ROOT/app/ios/build/processedResources/$KONAN/main/composeResources" "$STAGE/compose-resources/composeResources"
xcodegen generate --spec app/ios/native/project.yml
xcodebuild -project app/ios/native/LuminaIOS.xcodeproj -scheme LuminaIOS \
  -configuration Debug -sdk "$SDK" -destination "$DESTINATION" \
  -derivedDataPath "$ROOT/app/ios/build/xcode" CODE_SIGNING_ALLOWED=NO build
