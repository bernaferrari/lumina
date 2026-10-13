#!/usr/bin/env python3
"""Run the installer against a temporary home and fake host/service manager."""
import os
import json
from pathlib import Path
import subprocess
import tempfile

script = Path(__file__).with_name("setup-omarchy.sh").resolve()
release_version = subprocess.check_output(
    ["bash", str(script.with_name("release-metadata.sh")), "--version-only"], text=True
).strip()
with tempfile.TemporaryDirectory(prefix="lumina-setup-") as directory:
    root = Path(directory)
    home = root / "Home's space $literal %value"
    home.mkdir()
    commands = root / "commands"
    commands.mkdir()
    log = root / "calls"
    fake = commands / "host"
    fake.write_text(f'#!/bin/bash\nif [[ "${{1:-}}" == "--version" ]]; then\n  printf "lumina-host-agent {release_version}\\n"\n  exit 0\nfi\nprintf "host-export\\n" >> "$TEST_LOG"\n')
    fake.chmod(0o755)
    systemctl = commands / "systemctl"
    systemctl.write_text(
        '#!/usr/bin/env python3\n'
        'import json, os, pathlib, sys\n'
        'args = sys.argv[1:]\n'
        'with open(os.environ["TEST_LOG"], "a") as log: log.write("systemctl " + " ".join(args) + "\\n")\n'
        'path = pathlib.Path(os.environ["SERVICE_STATE"])\n'
        'state = json.loads(path.read_text()) if path.exists() else {"active": False, "enabled": False}\n'
        'action = args[1] if args[0] == "--user" else args[0]\n'
        'if action == "is-active": sys.exit(0 if state["active"] else 3)\n'
        'if action == "is-enabled":\n'
        ' print("enabled" if state["enabled"] else "static" if state.get("static") else "disabled")\n'
        ' sys.exit(0 if state["enabled"] or state.get("static") else 1)\n'
        'if action == "restart" and os.environ.get("FAIL_RESTART_ONCE") == "1":\n'
        ' failure = pathlib.Path(os.environ["RESTART_STATE"])\n'
        ' if not failure.exists(): failure.touch(); sys.exit(1)\n'
        'if action in ("start", "restart"): state["active"] = True\n'
        'if action == "stop": state["active"] = False\n'
        'if action == "enable": state["enabled"] = True\n'
        'if action == "disable": state["enabled"] = False\n'
        'path.write_text(json.dumps(state))\n'
    )
    systemctl.chmod(0o755)
    service_state = root / "service-state.json"
    env = dict(os.environ, SERVICE_STATE=str(service_state), HOME=str(home), XDG_CONFIG_HOME=str(home / ".config"),
               XDG_BIN_HOME=str(home / ".local/bin"), TEST_LOG=str(log),
               PATH=f"{commands}:{os.environ['PATH']}", WAYLAND_DISPLAY="wayland-test")
    args = ["bash", str(script), f"--binary={fake}", "--bind=100.64.0.1:4455", "--address=100.64.0.1:4455",
            f"--pairing={home / 'pair.txt'}"]
    # Upgrades preserve old local data for inspection/revocation, but never
    # install a listener that accepts the relay-known legacy credential.
    credential = home / ".config/lumina/host-password"
    credential.parent.mkdir(parents=True)
    credential.write_bytes(b"retained-legacy-data-that-is-not-authority")
    credential.chmod(0o600)
    subprocess.run(args, env=env, check=True, capture_output=True)
    before = credential.read_bytes()
    assert len(before) > 32 and credential.stat().st_mode & 0o777 == 0o600
    metadata_path = home / ".config/lumina/install-metadata.json"
    metadata = json.loads(metadata_path.read_text())
    assert metadata["schema"] == "lumina.install-metadata/v1"
    assert metadata["release_version"] == release_version
    assert metadata["binary"]["path"].endswith("/.local/bin/lumina-host-agent")
    assert metadata["trust"]["retained_on_update"] is True
    assert metadata["validation"]["signing"] == "unknown"
    trust_store = home / ".config/lumina/host-identity/device-trust.json"
    trust_store.write_text('{"device":"fixture"}\n')
    service = (home / ".config/systemd/user/lumina-host-agent.service").read_text()
    assert "$$literal %%value" in service
    assert '--bind "100.64.0.1:4455"' in service
    assert "StartLimitIntervalSec=0" in service
    assert "Restart=on-failure\nRestartSec=10s" in service
    escaped_trust_store = str(trust_store).replace("$", "$$").replace("%", "%%")
    assert f'--trust-store "{escaped_trust_store}"' in service
    assert "--require-pairing" in service, "application service must require independent pairing"
    assert "--device-password" not in service and before.decode() not in service
    calls = log.read_text()
    assert calls.index("host-export") < calls.index("systemctl --user restart")
    assert "import-environment" in calls and "WAYLAND_DISPLAY" in calls
    subprocess.run(args, env=env, check=True, capture_output=True)
    assert credential.read_bytes() == before, "Reinstall must preserve paired credentials"
    updated_metadata = json.loads(metadata_path.read_text())
    assert updated_metadata["previous_release_version"] == metadata["release_version"]
    active_binary = home / ".local/bin/lumina-host-agent"
    previous_binary = active_binary.with_name("lumina-host-agent.previous")
    previous_bytes = active_binary.read_bytes()
    replacement = commands / "replacement-host"
    replacement.write_text(
        '#!/bin/bash\n'
        'if [[ "${1:-}" == "--version" ]]; then\n'
        f'  printf "lumina-host-agent {release_version}\\n"\n'
        '  exit 0\n'
        'fi\n'
        'printf "replacement-host\\n" >> "$TEST_LOG"\n'
    )
    replacement.chmod(0o755)
    restart_state = root / "restart-failed-once"
    failed_upgrade = subprocess.run(
        ["bash", str(script), f"--binary={replacement}"],
        env=dict(env, FAIL_RESTART_ONCE="1", RESTART_STATE=str(restart_state)),
        capture_output=True,
        text=True,
    )
    assert failed_upgrade.returncode == 1, "failed service restart must fail the install"
    assert active_binary.read_bytes() == previous_bytes, "failed upgrade must restore the previous binary"
    assert (home / ".config/systemd/user/lumina-host-agent.service").read_text() == service, "rollback must restore the custom service configuration"
    assert not previous_binary.exists(), "successful rollback must consume the previous-binary snapshot"
    assert json.loads(service_state.read_text()) == {"active": True, "enabled": True}
    for state in ({"active": False, "enabled": False}, {"active": False, "enabled": False, "static": True}):
        service_state.write_text(json.dumps(state))
        restart_state.unlink()
        failed_upgrade = subprocess.run(
            ["bash", str(script), f"--binary={replacement}"],
            env=dict(env, FAIL_RESTART_ONCE="1", RESTART_STATE=str(restart_state)),
            capture_output=True, text=True,
        )
        assert failed_upgrade.returncode == 1
        assert json.loads(service_state.read_text()) == state, "rollback must preserve inactive / disabled / static state"
        assert active_binary.read_bytes() == previous_bytes
        assert (home / ".config/systemd/user/lumina-host-agent.service").read_text() == service

    assert "systemctl --user status lumina-host-agent.service" in failed_upgrade.stderr
    assert "journalctl --user -u lumina-host-agent.service" in failed_upgrade.stderr
    subprocess.run(["bash", str(script), "--uninstall"], env=env, check=True, capture_output=True)
    assert not (home / ".local/bin/lumina-host-agent").exists()
    assert not metadata_path.exists()
    assert credential.exists(), "Uninstall must retain trust data by default"
    assert trust_store.exists(), "Uninstall must retain the device trust store by default"
    subprocess.run(args, env=env, check=True, capture_output=True)
    subprocess.run(["bash", str(script), "--uninstall", "--delete-trust"], env=env, check=True, capture_output=True)
    assert not credential.exists()
    assert not trust_store.exists()
    assert not trust_store.parent.exists()
    invalid = subprocess.run(["bash", str(script), "--address=host:4433"], env=env, capture_output=True)
    assert invalid.returncode == 2
    missing_binary = subprocess.run(["bash", str(script)], env=env, capture_output=True)
    assert missing_binary.returncode == 2, "consumer install must require a matching binary"
    conflicting = subprocess.run(args + ["--build-from-source"], env=env, capture_output=True)
    assert conflicting.returncode == 2, "source fallback must be explicit"
    bad = commands / "bad-host"
    bad.write_text('#!/bin/bash\nif [[ "${1:-}" == "--version" ]]; then printf "lumina-host-agent 9.9.9\\n"; exit 0; fi\n')
    bad.chmod(0o755)
    mismatched = subprocess.run(
        ["bash", str(script), f"--binary={bad}"], env=env, capture_output=True
    )
    assert mismatched.returncode == 1, "installer must reject a mismatched host binary"
print("Installer checks passed: private credentials, literal paths, export ordering, reinstall stability, and rollback diagnostics.")
