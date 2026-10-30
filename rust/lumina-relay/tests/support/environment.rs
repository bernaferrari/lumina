// Configure the child's environment before it starts, so parallel tests never
// mutate process-global environment storage.
fn isolated_environment(values: &[(&str, Option<&str>)]) -> bool {
    let name = std::thread::current().name().expect("named test thread").to_owned();
    if std::env::var("LUMINA_ISOLATED_ENV_TEST").as_deref() == Ok(name.as_str()) {
        return false;
    }
    let mut child = std::process::Command::new(std::env::current_exe().unwrap());
    child.args(["--exact", &name, "--test-threads=1"])
        .env("LUMINA_ISOLATED_ENV_TEST", &name);
    for (key, value) in values {
        match value {
            Some(value) => { child.env(key, value); }
            None => { child.env_remove(key); }
        }
    }
    let output = child.output().expect("run isolated environment test");
    assert!(output.status.success(), "isolated test failed: {}{}",
        String::from_utf8_lossy(&output.stdout), String::from_utf8_lossy(&output.stderr));
    true
}
