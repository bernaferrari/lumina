#!/usr/bin/env python3
"""Hermetic command-runner tests; does not pretend to test streaming."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
with tempfile.TemporaryDirectory(prefix="lumina-soak-runner-") as directory:
    tmp = Path(directory)
    identity = tmp / "identity"
    identity.mkdir()
    for name in ("cert.der", "credential"):
        (identity / name).write_text("fixture-not-a-credential")
    (tmp / "classpath").write_text("fixture-classpath")
    binary = tmp / "bin"
    binary.mkdir()
    java = binary / "java"
    java.write_text('#!/bin/sh\nprintf "%s\\n" "$FIXTURE_JUNIT_OUTPUT"\nexit "${FIXTURE_JUNIT_STATUS:-0}"\n')
    java.chmod(0o755)
    env = {**os.environ, "PATH": f"{binary}:{os.environ['PATH']}",
           "LUMINA_ACCEPTANCE_HOST": "fixture.invalid:4434", "LUMINA_ACCEPTANCE_IDENTITY_DIR": str(identity),
           "LUMINA_ACCEPTANCE_SOAK_SECONDS": "30", "LUMINA_ACCEPTANCE_SOAK_LOG": str(tmp / "result.jsonl"),
           "LUMINA_ACCEPTANCE_CLASSPATH_FILE": str(tmp / "classpath")}
    for output, status, expected in [("OK (0 tests)", "0", False),
                                      ("native_soak passed seconds=30 revision=fixture control_acquired=false", "0", True),
                                      ("native_soak passed seconds=30 revision=fixture", "1", False)]:
        result = subprocess.run(["bash", str(ROOT / "scripts/native-session-soak.sh")], env={**env,
                                "FIXTURE_JUNIT_OUTPUT": output, "FIXTURE_JUNIT_STATUS": status}, capture_output=True, text=True)
        assert (result.returncode == 0) == expected, result.stdout + result.stderr
    result = subprocess.run(["bash", str(ROOT / "scripts/native-session-soak.sh")], env={**env,
                            "LUMINA_ACCEPTANCE_SOAK_SECONDS": "0"}, capture_output=True, text=True)
    assert result.returncode != 0
print("native session soak runner: skip, success, failure and invalid duration checks passed")
