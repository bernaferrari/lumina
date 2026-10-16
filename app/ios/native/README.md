# iOS application

The SwiftUI shell embeds the same shared Compose app used by Android and desktop. Invitation links are previewed in that shared UI before settings change.

From the repository root, with Xcode, CocoaPods, Rust iOS targets and XcodeGen installed:

```sh
./scripts/build-ios-app.sh simulator
# For an unsigned arm64 device build:
./scripts/build-ios-app.sh device
```

The script checks native artifact freshness, builds the shared framework, stages the correct platform frameworks, generates the Xcode project and builds an unsigned debug app. Generated projects and native binaries are ignored.

After building for `device`, open `LuminaIOS.xcodeproj` in Xcode and select your development team to sign and run on your iPhone or iPad. Signing credentials are never stored in this repository. Store distribution still requires app icons, signing, and physical-device acceptance.

## Versions

`CFBundleShortVersionString` and `CFBundleVersion` come from `gradle.properties`: `lumina.version` without any `-SNAPSHOT` suffix, and `lumina.versionCode`. `build-ios-app.sh` exports them as `LUMINA_MARKETING_VERSION` and `LUMINA_BUILD_NUMBER` before running XcodeGen, and checks the built `Info.plist` afterwards. To generate the project by hand:

```sh
eval "$(./scripts/build-ios-app.sh --print-version-env)"
export LUMINA_MARKETING_VERSION LUMINA_BUILD_NUMBER
xcodegen generate --spec app/ios/native/project.yml
```

A plain `xcodegen generate` without them still produces a project, but its "Check version" build phase fails the app build rather than shipping a blank or stale version. `scripts/release-metadata.sh` fails if `project.yml` hard-codes a version that differs from Gradle.

## Background modes

No `UIBackgroundModes` are declared, on purpose. A remote session does not continue in the background: iOS suspends Lumina (remote audio stops with it), the video surface detaches, and the app lock re-engages. Nothing uses `beginBackgroundTask` or `BGTaskScheduler`. Keeping a session alive in the background would need a deliberate design (battery, privacy, and audible content to justify the `audio` mode), and App Review rejects modes an app does not use.

## Shell tests

The Swift shell's own logic lives in `Sources/Shell` without `import Lumina`: the toolbar command names Compose expects, the ARGB accent conversion, the `lumina://` link guard, and the iOS 26 navigation stack. `LuminaShellTests` compiles those files with `Tests/` directly, so it needs neither Gradle nor the Kotlin framework:

```sh
./scripts/test-ios-shell.sh            # newest available iPhone simulator
./scripts/test-ios-shell.sh <udid>     # a specific simulator
```

Navigation stack tests need an iOS 26 or later simulator and are skipped on older runtimes.
