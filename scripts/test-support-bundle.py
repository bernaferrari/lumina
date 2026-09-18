#!/usr/bin/env python3
"""Exercise the support archive allowlist without touching user data."""
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile


root = Path(__file__).resolve().parents[1]
script = root / "scripts/support-bundle.sh"

with tempfile.TemporaryDirectory(prefix="lumina-support-test-") as directory:
    temp = Path(directory)
    output = temp / "bundle.tar.gz"
    manifest = temp / "manifest.json"
    home = temp / "home"
    home.mkdir()
    health = temp / "runtime-health.json"
    health.write_text(json.dumps({
        "schema": 1,
        "product": "LuminaFlex",
        "platform": "test",
        "launches": 2,
        "cleanShutdowns": 1,
        "crashes": 0,
        "currentRunClean": True,
        "lastCleanShutdownUtc": "2026-09-18T00:00:00Z",
        "lastCrashCategory": None,
        "lastCrashUtc": None,
        "lastLaunchUtc": "2026-09-18T00:00:00Z",
    }) + "\n")
    env = dict(os.environ, HOME=str(home), LUMINA_RUNTIME_HEALTH_FILE=str(health),
               OUTPUT=str(output), MANIFEST=str(manifest))
    subprocess.run(["bash", str(script)], cwd=root, env=env, check=True,
                   capture_output=True, text=True)

    report = json.loads(manifest.read_text(encoding="utf-8"))
    assert report["status"] == "ready"
    assert report["privacy_model"] == "explicit_allowlist"
    with tarfile.open(output, "r:gz") as archive:
        names = {name.removeprefix("./") for name in archive.getnames()}
        assert "system.json" in names
        assert "PRIVACY.txt" in names
        assert "evidence/runtime-health.json" in names
        forbidden = ("credentials", "password", "clipboard", "screenshot", "endpoint", "hostname", "user-files")
        assert not any(any(term in name.lower() for term in forbidden) for name in names)
        system = json.loads(archive.extractfile("./system.json").read())
        assert system["product"] == "LuminaFlex"

    bad_health = temp / "bad-health.json"
    bad_health.write_text(json.dumps({"schema": 1, "product": "LuminaFlex", "secret": "must-not-export"}))
    bad_env = dict(env, LUMINA_RUNTIME_HEALTH_FILE=str(bad_health), OUTPUT=str(temp / "bad.tar.gz"),
                   MANIFEST=str(temp / "bad.json"))
    rejected = subprocess.run(["bash", str(script)], cwd=root, env=bad_env,
                              capture_output=True, text=True)
    assert rejected.returncode != 0

print("support bundle checks passed")
