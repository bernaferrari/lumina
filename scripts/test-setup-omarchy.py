#!/usr/bin/env python3
"""Run the installer against a temporary home and fake host/service manager."""
import os
import json
from pathlib import Path
import subprocess
import tempfile

script = Path(__file__).with_name("setup-omarchy.sh").resolve()
with tempfile.TemporaryDirectory(prefix="lumina-setup-") as directory:
    root = Path(directory)
    home = root / "Home's space $literal %value"
    home.mkdir()
    commands = root / "commands"
    commands.mkdir()
    log = root / "calls"
    fake = commands / "host"
    fake.write_text('#!/bin/bash\nprintf "host-export\\n" >> "$TEST_LOG"\n')
    fake.chmod(0o755)
    systemctl = commands / "systemctl"
    systemctl.write_text('#!/bin/bash\nprintf "systemctl %s\\n" "$*" >> "$TEST_LOG"\n')
    systemctl.chmod(0o755)
    env = dict(os.environ, HOME=str(home), XDG_CONFIG_HOME=str(home / ".config"),
               XDG_BIN_HOME=str(home / ".local/bin"), TEST_LOG=str(log),
               PATH=f"{commands}:{os.environ['PATH']}", WAYLAND_DISPLAY="wayland-test")
    args = ["bash", str(script), f"--binary={fake}", "--bind=100.64.0.1:4455", "--address=100.64.0.1:4455",
            f"--pairing={home / 'pair.txt'}"]
    subprocess.run(args, env=env, check=True, capture_output=True)
    credential = home / ".config/lumina/host-password"
    before = credential.read_bytes()
    assert len(before) > 32 and credential.stat().st_mode & 0o777 == 0o600
    metadata_path = home / ".config/lumina/install-metadata.json"
    metadata = json.loads(metadata_path.read_text())
    assert metadata["schema"] == "luminaflex.install-metadata/v1"
    assert metadata["binary"]["path"].endswith("/.local/bin/lumina-host-agent")
    assert metadata["trust"]["retained_on_update"] is True
    assert metadata["validation"]["signing"] == "unknown"
    trust_store = home / ".config/lumina/host-identity/device-trust.json"
    trust_store.write_text('{"device":"fixture"}\n')
    service = (home / ".config/systemd/user/lumina-host-agent.service").read_text()
    assert "$$literal %%value" in service
    assert '--bind "100.64.0.1:4455"' in service
    escaped_trust_store = str(trust_store).replace("$", "$$").replace("%", "%%")
    assert f'--trust-store "{escaped_trust_store}"' in service
    assert "--device-password-file" in service and before.decode() not in service
    calls = log.read_text()
    assert calls.index("host-export") < calls.index("systemctl --user restart")
    assert "import-environment" in calls and "WAYLAND_DISPLAY" in calls
    subprocess.run(args, env=env, check=True, capture_output=True)
    assert credential.read_bytes() == before, "Reinstall must preserve paired credentials"
    updated_metadata = json.loads(metadata_path.read_text())
    assert updated_metadata["previous_release_version"] == metadata["release_version"]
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
print("Installer checks passed: private credentials, literal paths, export ordering, reinstall stability.")
