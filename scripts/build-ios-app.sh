#!/usr/bin/env bash
# Build a runnable iOS shell from current source; generated products stay ignored.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"
# The app's CFBundleShortVersionString/CFBundleVersion come from gradle.properties:
# lumina.version without -SNAPSHOT, and lumina.versionCode. project.yml reads these two
# variables when XcodeGen generates the project.
version_env() {
  python3 -c '
import re, sys
text = open(sys.argv[1], encoding="utf-8").read()
def prop(name):
    match = re.search(r"(?m)^\s*" + re.escape(name) + r"\s*=\s*(.+?)\s*$", text)
    if not match:
        sys.exit("FAIL: gradle.properties has no " + name)
    return match.group(1)
version = prop("lumina.version").removesuffix("-SNAPSHOT")
build = prop("lumina.versionCode")
if not re.fullmatch(r"\d+\.\d+\.\d+", version) or not re.fullmatch(r"[1-9]\d*", build):
    sys.exit(f"FAIL: unusable iOS version {version!r} ({build!r}) in gradle.properties")
print(f"LUMINA_MARKETING_VERSION={version}")
print(f"LUMINA_BUILD_NUMBER={build}")
' "$ROOT/gradle.properties"
}
if [ "${1:-}" = --print-version-env ]; then version_env; exit 0; fi
VERSION_ENV=$(version_env)
eval "$VERSION_ENV"
export LUMINA_MARKETING_VERSION LUMINA_BUILD_NUMBER
PLATFORM=${1:-simulator}
CONFIGURATION=Debug
NATIVE_PROFILE=debug
case "$PLATFORM" in
  # Simulator apps are signed ad hoc ("Sign to Run Locally"): unsigned ones get no Keychain,
  # and Lumina keeps its credential key there. Device builds stay unsigned until a team is chosen.
  simulator) TARGET=IosSimulatorArm64; KONAN=iosSimulatorArm64; SDK=iphonesimulator; DESTINATION='generic/platform=iOS Simulator'; SIGNING=(CODE_SIGN_IDENTITY=- CODE_SIGNING_ALLOWED=YES) ;;
  device) TARGET=IosArm64; KONAN=iosArm64; SDK=iphoneos; DESTINATION='generic/platform=iOS'; SIGNING=(CODE_SIGNING_ALLOWED=NO) ;;
  archive)
    TARGET=IosArm64; KONAN=iosArm64; SDK=iphoneos; DESTINATION='generic/platform=iOS'
    CONFIGURATION=Release; NATIVE_PROFILE=release
    if [[ ! "${LUMINA_IOS_DEVELOPMENT_TEAM:-}" =~ ^[A-Z0-9]{10}$ ]]; then
      echo 'Set LUMINA_IOS_DEVELOPMENT_TEAM to the Apple team for this archive.' >&2
      exit 2
    fi
    SIGNING=(CODE_SIGNING_ALLOWED=YES DEVELOPMENT_TEAM="$LUMINA_IOS_DEVELOPMENT_TEAM")
    ;;
  *) echo 'Usage: scripts/build-ios-app.sh [simulator|device|archive|--print-version-env]' >&2; exit 2 ;;
esac
command -v xcodegen >/dev/null || { echo 'Install XcodeGen from its official package before building the iOS app.' >&2; exit 2; }
if [[ "$PLATFORM" == archive ]] || ! ./scripts/check-ios-artifact.sh; then
  MOBILE_SCOPE=ios ./scripts/build-rust-mobile.sh "$NATIVE_PROFILE"
fi
./gradlew ":app:ios:link${CONFIGURATION}Framework$TARGET" ":app:ios:assemble${TARGET}MainResources" \
  ":app:ios:${KONAN}AggregateResources" --console=plain --max-workers=2 --no-daemon
STAGE="$ROOT/app/ios/build/xcodeNative"
mkdir -p "$STAGE"
# Remove previous platform slices before copying; copying into an existing
# framework would nest the bundle and could leave incompatible stale files.
rm -rf "$STAGE/Lumina.framework" "$STAGE/LuminaFfi.framework"
cp -rf "$ROOT/app/ios/build/bin/$KONAN/${NATIVE_PROFILE}Framework/Lumina.framework" "$STAGE/Lumina.framework"
POD_ROOT="$ROOT/shared/engine/build/cocoapods/synthetic/ios"
if [[ "$PLATFORM" == archive ]]; then
  xcodebuild -project "$POD_ROOT/Pods/Pods.xcodeproj" -target LuminaFfi \
    -configuration Release -sdk "$SDK" CONFIGURATION_BUILD_DIR="$STAGE/pod-release" \
    CODE_SIGNING_ALLOWED=NO build
  POD_FRAMEWORK="$STAGE/pod-release/LuminaFfi.framework"
else
  POD_FRAMEWORK="$POD_ROOT/build/Debug-$SDK/LuminaFfi/LuminaFfi.framework"
fi
cp -rf "$POD_FRAMEWORK" "$STAGE/LuminaFfi.framework"
rm -rf "$STAGE/compose-resources"
mkdir -p "$STAGE/compose-resources"
cp -rf "$ROOT/app/ios/build/kotlin-multiplatform-resources/aggregated-resources/$KONAN/composeResources" \
  "$STAGE/compose-resources/composeResources"
python3 scripts/check-ios-resources.py "$KONAN" "$STAGE/compose-resources/composeResources"
xcodegen generate --spec app/ios/native/project.yml
XCODE_ARGS=(-project app/ios/native/LuminaIOS.xcodeproj -scheme LuminaIOS
  -configuration "$CONFIGURATION" -sdk "$SDK" -destination "$DESTINATION"
  -derivedDataPath "$ROOT/app/ios/build/xcode" "${SIGNING[@]}")
if [[ "$PLATFORM" == archive ]]; then
  ARCHIVE_PATH="${LUMINA_IOS_ARCHIVE_PATH:-$ROOT/app/ios/build/archives/Lumina-$LUMINA_MARKETING_VERSION-$LUMINA_BUILD_NUMBER.xcarchive}"
  if [[ -e "$ARCHIVE_PATH" ]]; then
    echo "An archive already exists at $ARCHIVE_PATH. Choose a fresh LUMINA_IOS_ARCHIVE_PATH." >&2
    exit 2
  fi
  xcodebuild "${XCODE_ARGS[@]}" -archivePath "$ARCHIVE_PATH" archive
  APP="$ARCHIVE_PATH/Products/Applications/LuminaIOS.app"
  codesign --verify --deep --strict "$APP"
  test -f "$APP/embedded.mobileprovision"
else
  xcodebuild "${XCODE_ARGS[@]}" build
  APP="$ROOT/app/ios/build/xcode/Build/Products/$CONFIGURATION-$SDK/LuminaIOS.app"
fi
python3 scripts/check-ios-resources.py "$KONAN" "$APP/compose-resources/composeResources"
APP_PLIST="$APP/Info.plist"
BUILT_VERSION=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$APP_PLIST")
BUILT_BUILD=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$APP_PLIST")
if [ "$BUILT_VERSION" != "$LUMINA_MARKETING_VERSION" ] || [ "$BUILT_BUILD" != "$LUMINA_BUILD_NUMBER" ]; then
  echo "FAIL: LuminaIOS.app is $BUILT_VERSION ($BUILT_BUILD); gradle.properties says $LUMINA_MARKETING_VERSION ($LUMINA_BUILD_NUMBER)" >&2
  exit 1
fi
echo "LuminaIOS.app version $BUILT_VERSION ($BUILT_BUILD) at $APP"
