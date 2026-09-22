fn main() {
    // Tests can share ScreenCaptureKit through Cargo feature unification.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("macos") {
        println!("cargo:rustc-link-arg=-Wl,-rpath,/usr/lib/swift");
    }
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        cc::Build::new()
            .file("native/vt_decode_bridge.m")
            .file("native/lumina_present.m")
            .flag("-fobjc-arc")
            .compile("vt_decode_bridge");
        println!("cargo:rerun-if-changed=native/vt_decode_bridge.m");
        println!("cargo:rerun-if-changed=native/vt_decode_bridge.h");
        println!("cargo:rerun-if-changed=native/lumina_present.m");
        println!("cargo:rerun-if-changed=native/lumina_present.h");
        println!("cargo:rustc-link-lib=framework=VideoToolbox");
        println!("cargo:rustc-link-lib=framework=CoreMedia");
        println!("cargo:rustc-link-lib=framework=CoreVideo");
        println!("cargo:rustc-link-lib=framework=Accelerate");
        println!("cargo:rustc-link-lib=framework=Foundation");
        println!("cargo:rustc-link-lib=framework=AVFoundation");
        println!("cargo:rustc-link-lib=framework=QuartzCore");
        println!("cargo:rustc-link-lib=framework=AppKit");
    }
}
