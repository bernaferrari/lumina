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
