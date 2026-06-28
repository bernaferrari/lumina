fn main() {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        cc::Build::new()
            .file("native/vt_bridge.m")
            .flag("-fobjc-arc")
            .compile("vt_bridge");
        println!("cargo:rerun-if-changed=native/vt_bridge.m");
        println!("cargo:rerun-if-changed=native/vt_bridge.h");
        println!("cargo:rustc-link-lib=framework=VideoToolbox");
        println!("cargo:rustc-link-lib=framework=CoreMedia");
        println!("cargo:rustc-link-lib=framework=CoreVideo");
        println!("cargo:rustc-link-lib=framework=Foundation");
    }

    // SVT-AV1: link to the system library (brew install svt-av1 / apt install svt-av1).
    // No source build — keeps dev iteration fast (~0s vs 15min).
    #[cfg(feature = "svt-av1-encode")]
    {
        println!("cargo:rustc-link-lib=dylib=SvtAv1Enc");
    }
}
