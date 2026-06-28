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
    // SVT-AV1 linking is handled by the shiguredo_svt_av1 crate's build script
    // (source-build feature compiles + links libSvtAv1Enc statically).
}
