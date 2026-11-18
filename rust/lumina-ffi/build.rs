fn main() {
    let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../..");
    let properties = root.join("gradle.properties");
    println!("cargo:rerun-if-changed={}", properties.display());
    let text = std::fs::read_to_string(properties).expect("read runtime build contract");
    let property = |key: &str| {
        text.lines()
            .find_map(|line| line.strip_prefix(key))
            .expect("runtime build property")
            .trim()
            .to_owned()
    };
    let source_revision = std::env::var("LUMINA_SOURCE_REVISION").unwrap_or_else(|_| {
        let python = if cfg!(windows) { "python" } else { "python3" };
        let script = root.join("scripts/native-source-identity.py");
        let run = |arg: Option<&str>| {
            let output = std::process::Command::new(python)
                .arg(&script)
                .arg(&root)
                .args(arg)
                .output()
                .expect("run native source identity script");
            assert!(
                output.status.success(),
                "native source identity failed: {}",
                String::from_utf8_lossy(&output.stderr)
            );
            output.stdout
        };
        for path in run(Some("--watch-paths")).split(|byte| *byte == 0) {
            if let Ok(path) = std::str::from_utf8(path)
                && !path.is_empty()
                && !path.contains(['\n', '\r'])
            {
                println!("cargo:rerun-if-changed={path}");
            }
        }
        String::from_utf8(run(None)).unwrap().trim().to_owned()
    });
    let defaults = [
        ("LUMINA_SOURCE_REVISION", source_revision),
        (
            "LUMINA_BUILD_ID",
            property("lumina.version=")
                .trim_end_matches("-SNAPSHOT")
                .to_owned(),
        ),
        ("LUMINA_ABI_ID", property("lumina.nativeAbi=")),
    ];
    let mut identity = Vec::new();
    for (key, default) in defaults {
        println!("cargo:rerun-if-env-changed={key}");
        let value = std::env::var(key).unwrap_or(default);
        assert!(
            !value.is_empty()
                && value.len() <= 128
                && value
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-')),
            "invalid runtime identity token"
        );
        println!("cargo:rustc-env={key}={value}");
        identity.push(value);
    }
    let stamp = format!(
        "lumina-native-identity/v1|{}|{}|{}\0",
        identity[0], identity[1], identity[2]
    );
    let bytes = stamp
        .as_bytes()
        .iter()
        .map(u8::to_string)
        .collect::<Vec<_>>()
        .join(",");
    let out = std::path::PathBuf::from(std::env::var_os("OUT_DIR").unwrap());
    std::fs::write(
        out.join("native_identity_stamp.rs"),
        format!(
            "#[used]\n#[unsafe(no_mangle)]\npub static LUMINA_RUNTIME_IDENTITY_STAMP: [u8; {}] = [{}];\n",
            stamp.len(),
            bytes
        ),
    )
    .unwrap();
    // ScreenCaptureKit's Swift bridge resolves runtime libraries from the OS
    // dyld cache. Packaged apps must not depend on a developer's DYLD settings.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("macos") {
        println!("cargo:rustc-link-arg=-Wl,-rpath,/usr/lib/swift");
    }
}
