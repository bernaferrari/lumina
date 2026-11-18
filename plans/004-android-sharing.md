# 004 Make Android sharing consent and control safe

Planned at `6f7991d0`, November 17, 2026. P1 for Android hosting, medium effort, high fix risk for input geometry. Independent of the Android viewer release.

The consent activity forwards successful projection consent, but the service treats `Activity.RESULT_OK` as the missing-value sentinel and exits immediately. Restoring startup makes it possible to exercise existing risks around projection geometry and a late stop.

## Scope and current state

- `shared/ui/src/androidMain/kotlin/com/lumina/ui/platform/HostModeButton.android.kt:76–83` hands the approved result to host startup.
- `shared/engine/src/androidMain/kotlin/com/lumina/engine/host/AndroidHostService.kt:90–108` stops for a result of -1. The stop path and projection callback at lines 76 and 301 remove foreground state and stop the service after releasing the lifecycle lock.
- `AndroidHostService.kt:272–320` captures initial dimensions and handles only projection stop. `AndroidRemoteInputInjector.kt` maps into the device display. The default projection picker supports selecting an app.
- Scope includes these Android entry points, their lifecycle tests and qualified capability documentation. Keep iOS hosting, remote viewer navigation and capture codecs independent.

Compare these paths with `git diff 6f7991d0..HEAD -- shared/engine/src/androidMain shared/ui/src/androidMain app/android`.

## Work

1. Check that the action and consent extras exist, then separately require `Activity.RESULT_OK` and its projection data. Admit real accepted consent once; cancel, incomplete extras and null process restart exit cleanly. Characterize valid, denied, missing and duplicate starts using the current Android test setup.
2. Carry an owner through projection callbacks and notification/service lifetime. Stop processing for a retired projection before updating current notification state; use a matching Android start ID where needed. Simulate stop A and start B with callback A delivered late.
3. Require known full-display geometry for input. Permit view-only app sharing when its relationship to the device coordinate space is unknown. Apply capture resize callbacks in the supported API range, invalidate old pointer coordinates and resume input after a frame for the current geometry. Use Android SDK platforms corresponding to the project's minimum and target.
4. Run a clean current `MOBILE_SCOPE=android ./scripts/build-rust-mobile.sh release`, `./scripts/check-android-jni.sh` and `./gradlew :app:android:testDebugUnitTest :shared:engine:testAndroidHostTest :app:android:lintRelease :app:android:assembleRelease --no-daemon`. All should pass. With a signed test build, accept the system consent, connect from an authorized viewer and check full-display/app-only capture, rotate, stop and re-share on a phone and tablet. Record first video, correct input and stop/restart outcomes.

Ready for advertising after the physical MediaProjection journey succeeds and input is restricted to known geometry. Keep unsupported presentation and audio behavior explicit in the capability matrix.

[Android result constant](https://developer.android.com/reference/android/app/Activity#RESULT_OK), [projection sizing](https://developer.android.com/media/grow/media-projection#size-changes).
