#!/usr/bin/env bash
# Build a runnable iOS shell from current source; generated products stay ignored.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
PLATFORM=${1:-simulator}
case "$PLATFORM" in
  # Simulator apps are signed ad hoc ("Sign to Run Locally"): unsigned ones get no Keychain,
  # and Lumina keeps its credential key there. Device builds stay unsigned until a team is chosen.
  simulator) TARGET=IosSimulatorArm64; KONAN=iosSimulatorArm64; SDK=iphonesimulator; DESTINATION='generic/platform=iOS Simulator'; SIGNING=(CODE_SIGN_IDENTITY=- CODE_SIGNING_ALLOWED=YES) ;;
  device) TARGET=IosArm64; KONAN=iosArm64; SDK=iphoneos; DESTINATION='generic/platform=iOS'; SIGNING=(CODE_SIGNING_ALLOWED=NO) ;;
  *) echo 'Usage: scripts/build-ios-app.sh [simulator|device]' >&2; exit 2 ;;
esac
command -v xcodegen >/dev/null || { echo 'Install XcodeGen from its official package before building the iOS app.' >&2; exit 2; }
if ! ./scripts/check-ios-artifact.sh; then
  MOBILE_SCOPE=ios ./scripts/build-rust-mobile.sh debug
fi
./gradlew ":app:ios:linkDebugFramework$TARGET" ":app:ios:assemble${TARGET}MainResources" \
  ":app:ios:${KONAN}AggregateResources" --console=plain --max-workers=2 --no-daemon
STAGE="$ROOT/app/ios/build/xcodeNative"
mkdir -p "$STAGE"
# Remove previous platform slices before copying; copying into an existing
# framework would nest the bundle and could leave incompatible stale files.
rm -rf "$STAGE/Lumina.framework" "$STAGE/LuminaFfi.framework"
cp -rf "$ROOT/app/ios/build/bin/$KONAN/debugFramework/Lumina.framework" "$STAGE/Lumina.framework"
cp -rf "$ROOT/shared/engine/build/cocoapods/synthetic/ios/build/Debug-$SDK/LuminaFfi/LuminaFfi.framework" "$STAGE/LuminaFfi.framework"
rm -rf "$STAGE/compose-resources"
mkdir -p "$STAGE/compose-resources"
cp -rf "$ROOT/app/ios/build/kotlin-multiplatform-resources/aggregated-resources/$KONAN/composeResources" \
  "$STAGE/compose-resources/composeResources"
python3 scripts/check-ios-resources.py "$KONAN" "$STAGE/compose-resources/composeResources"
xcodegen generate --spec app/ios/native/project.yml
xcodebuild -project app/ios/native/LuminaIOS.xcodeproj -scheme LuminaIOS \
  -configuration Debug -sdk "$SDK" -destination "$DESTINATION" \
  -derivedDataPath "$ROOT/app/ios/build/xcode" "${SIGNING[@]}" build
python3 scripts/check-ios-resources.py "$KONAN" \
  "$ROOT/app/ios/build/xcode/Build/Products/Debug-$SDK/LuminaIOS.app/compose-resources/composeResources"
