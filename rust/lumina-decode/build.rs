fn main() {
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if target_os == "macos" {
        println!("cargo:rustc-link-arg=-Wl,-rpath,/usr/lib/swift");
    }
    #[cfg(feature = "videotoolbox")]
    if matches!(target_os.as_str(), "macos" | "ios") {
        cc::Build::new()
            .file("native/vt_decode_bridge.m")
            .flag("-fobjc-arc")
            .compile("vt_decode_bridge");
        println!("cargo:rerun-if-changed=native/vt_decode_bridge.m");
        println!("cargo:rerun-if-changed=native/vt_decode_bridge.h");
        for framework in [
            "VideoToolbox",
            "CoreMedia",
            "CoreVideo",
            "Accelerate",
            "Foundation",
        ] {
            println!("cargo:rustc-link-lib=framework={framework}");
        }
        // The desktop presenter uses AppKit; mobile owns its UIKit presentation view.
        if target_os == "macos" {
            cc::Build::new()
                .file("native/lumina_present.m")
                .flag("-fobjc-arc")
                .compile("lumina_present");
            println!("cargo:rerun-if-changed=native/lumina_present.m");
            println!("cargo:rerun-if-changed=native/lumina_present.h");
            for framework in ["AVFoundation", "QuartzCore", "AppKit"] {
                println!("cargo:rustc-link-lib=framework={framework}");
            }
        }
    }
}
