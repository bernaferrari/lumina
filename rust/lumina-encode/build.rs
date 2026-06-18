fn main() {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        cc::Build::new()
            .file("native/vt_av1_bridge.m")
            .flag("-fobjc-arc")
            .compile("vt_av1_bridge");
        println!("cargo:rerun-if-changed=native/vt_av1_bridge.m");
        println!("cargo:rerun-if-changed=native/vt_av1_bridge.h");
        println!("cargo:rustc-link-lib=framework=VideoToolbox");
        println!("cargo:rustc-link-lib=framework=CoreMedia");
        println!("cargo:rustc-link-lib=framework=CoreVideo");
        println!("cargo:rustc-link-lib=framework=Foundation");
    }
}