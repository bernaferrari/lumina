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
    let revision = std::process::Command::new("git")
        .args(["rev-parse", "HEAD"])
        .current_dir(&root)
        .output()
        .expect("resolve source revision");
    assert!(revision.status.success(), "source revision is required");
    // Watch the actual ref as well as HEAD, including linked checkouts.
    for name in ["HEAD", "refs/heads/main", "packed-refs"] {
        if let Ok(output) = std::process::Command::new("git")
            .args(["rev-parse", "--git-path", name])
            .current_dir(&root)
            .output()
        {
            println!(
                "cargo:rerun-if-changed={}",
                root.join(String::from_utf8_lossy(&output.stdout).trim())
                    .display()
            );
        }
    }
    let defaults = [
        (
            "LUMINA_SOURCE_REVISION",
            String::from_utf8(revision.stdout)
                .unwrap()
                .trim()
                .to_owned(),
        ),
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
