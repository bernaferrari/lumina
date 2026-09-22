fn main() {
    // ScreenCaptureKit's Swift bridge resolves runtime libraries from the OS
    // dyld cache. Packaged apps must not depend on a developer's DYLD settings.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("macos") {
        println!("cargo:rustc-link-arg=-Wl,-rpath,/usr/lib/swift");
    }
}
