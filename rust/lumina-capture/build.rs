fn main() {
    // Tests share ScreenCaptureKit through workspace feature unification.
    // Its Swift runtime lives in the system dyld cache, not a developer library path.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("macos") {
        println!("cargo:rustc-link-arg=-Wl,-rpath,/usr/lib/swift");
    }

    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if target_os == "macos" {
        cc::Build::new()
            .file("native/display_name.m")
            .flag("-fobjc-arc")
            .compile("lumina_display_name");
        println!("cargo:rerun-if-changed=native/display_name.m");
        println!("cargo:rerun-if-changed=native/display_name.h");
        println!("cargo:rustc-link-lib=framework=AppKit");
        println!("cargo:rustc-link-lib=framework=CoreGraphics");
        println!("cargo:rustc-link-lib=framework=CoreFoundation");
    }
}
