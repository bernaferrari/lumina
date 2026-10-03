# Desktop development with Compose Hot Reload

Run the full desktop app with the real connection backends and saved settings:

```sh
# Build native binaries once, and again after changing Rust or the build identity.
SKIP_MOBILE=1 ./scripts/build-rust.sh debug
./gradlew :app:desktop:hotRunDesktop --auto
```

Save Kotlin UI changes to recompile and reload the running application. This uses the normal `com.lumina.desktop.MainKt` entry point, including Koin, discovery, persistent profiles, and native transports. It is not a preview or fixture. Resize its window to check adaptive layouts.

Compose Multiplatform includes the Hot Reload plugin. The Foojay resolver provisions the JetBrains Runtime needed for reloading; the app compiles to Java 17, matching the shared modules. The initial run may download the runtime. No emulator is needed.

For explicit reloads instead of file watching:

```sh
./gradlew :app:desktop:hotRunDesktop
# In another terminal after editing:
./gradlew :app:desktop:reload
```

The reload/build log is `app/desktop/build/run/desktopMain/desktopMain.chr.log`. A successful initial launch is followed by an initial compiler pass; subsequent source edits should produce another successful reload in that log.

Do not invoke explicit reload while `--auto` is active. Stop the run with Ctrl+C. Gradle/dependency changes and Rust changes require a restart; UI hot reload does not replace loaded native libraries. State initialized outside the Compose UI may also require a restart. If the JetBrains Runtime reports a class-redefinition error after a structural edit, stop and relaunch the hot-run task to load the final classes cleanly.

The hot-run task verifies that `rust/target/debug` contains both the host agent and FFI library, sets `LUMINA_NATIVE_PROFILE=debug`, and starts from the repository root. `NativeLibraryLoader` finds that directory and sets JNA's library path; no `DYLD_LIBRARY_PATH` or credential environment variables are needed. The normal build-identity checks remain enabled, so rebuild the Rust binaries if the app reports a stale native build. A requested `cargo clean` removes this development runtime; rebuild it before starting another hot-reload session. Packaged apps keep their separately staged binaries.

## Moonlight phone comparison

Run the real desktop UI with a temporary 1280×720, 60 fps, 10 Mbps Sunshine request:

```sh
LUMINA_SUNSHINE_COMPARISON=moonlight-default LUMINA_SUNSHINE_DIAGNOSTICS=1 \
  ./gradlew :app:desktop:hotRunDesktop --auto
```

The override applies before the shared session starts, so its diagnostics describe the actual request. It preserves the saved endpoint, pairing identity and negotiated codec, logs only the workload and codec, and does not write saved settings. HDR is not requested by the current Sunshine request model. A normal launch without the variable uses the configured quality profile. Restart the hot-run task to change environment variables or load a rebuilt Rust library.

This launch starts only the viewer. Sunshine must already be running on a healthy host; see the recorded Omarchy capture/GPU failure before enabling capture on that machine.

Official reference: [JetBrains Compose Hot Reload setup and CLI tasks](https://github.com/JetBrains/compose-hot-reload#use-compose-hot-reload).
