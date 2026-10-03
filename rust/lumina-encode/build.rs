fn main() {
    // Tests share ScreenCaptureKit through workspace feature unification.
    // Its Swift runtime lives in the system dyld cache, not a developer library path.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("macos") {
        println!("cargo:rustc-link-arg=-Wl,-rpath,/usr/lib/swift");
    }

    #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
    {
        let libraries = ["libavcodec", "libavutil", "libva", "libva-drm"];
        let mut build = cc::Build::new();
        build.file("native/vaapi_bridge.c");
        for name in libraries {
            let library = pkg_config::Config::new()
                .probe(name)
                .unwrap_or_else(|error| {
                    panic!("vaapi-encode needs {name} development headers and library: {error}")
                });
            for include_dir in library.include_paths {
                build.include(include_dir);
            }
        }
        build.compile("lumina_vaapi_bridge");
        println!("cargo:rerun-if-changed=native/vaapi_bridge.c");
        println!("cargo:rerun-if-changed=native/vaapi_bridge.h");
    }
    #[cfg(feature = "vpx")]
    {
        let mut build = cc::Build::new();
        build.file("native/vpx_encoder_config.c");
        if let Some(include_dir) = std::env::var_os("VPX_INCLUDE_DIR") {
            build.include(include_dir);
        } else if let Ok(library) = pkg_config::Config::new().cargo_metadata(false).probe("vpx") {
            for include_dir in library.include_paths {
                build.include(include_dir);
            }
        }
        build.compile("lumina_vpx_encoder_config");
        println!("cargo:rerun-if-changed=native/vpx_encoder_config.c");
        println!("cargo:rerun-if-env-changed=VPX_INCLUDE_DIR");
    }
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
