#!/usr/bin/env python3
"""Run isolated installer, packaging, resource and contract regressions without live hosts.

Every selected check is hermetic: fixtures and temporary directories only, no
network, device, GPU-only path, or compiled Lumina artifact. Checks needing a
compiled JNI library, Rust FFI library, JVM app image or native renderer stay in
the CI job that builds that product; they cannot honestly be counted as passes
here. Device and live-host checks are listed in docs/REPOSITORY_MAP.md.

A check whose interpreter or tool is missing is skipped locally but fails when
CI is set, so a CI runner can never silently skip one.
"""
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
TIMEOUT = 300
# name -> extra tools required beyond the script's interpreter.
CHECKS = {
    "test-analyze-stage-trace.py": (), "test-demo-relay.py": (), "test-host-updates.py": (),
    "test-ios-freshness.py": (), "test-macos-release.py": (), "test-native-cpu-first-pairing.py": (),
    "test-native-lan-firewall.py": (), "test-omarchy-menu.py": (), "test-omarchy-readiness.py": (),
    "test-package-desktop-invitations.py": (), "test-package-desktop.py": (),
    "test-package-native-cpu-host.py": (), "test-platform-resources.py": (),
    "test-setup-native-cpu.py": (), "test-setup-omarchy.py": (), "test-setup-sunshine-cpu.py": (),
    "test-support-bundle.py": (), "test-previous-appcast.py": (), "test-release-installer.py": (),
    "test-release-ci.py": (), "test-check-release-version.py": (), "test-omarchy-install.py": (), "test-omarchy-remove.py": (),
    "test-omarchy-service.mjs": (),
    "test-quality-evidence.mjs": (), "test-native-session-soak.py": (),
    "check-docs.sh": ("git",),
    "test-release-metadata.sh": (),
    "test-release-candidate.py": ("git", "openssl"),
    "test-native-source-identity.py": ("git",),
    "test-artifact-identity.sh": ("git", "cargo"),
    # Compiles the production invitation channel with kotlinc; no UI or network.
    "test-desktop-invitation-process.py": ("kotlinc", "java"),
}
if sys.platform == "darwin":
    CHECKS["test-macos-dmg-contents.py"] = ()
    # Real VideoToolbox decode of a checked-in H.264 fixture; software decode suffices.
    CHECKS["test-native-decoder-resize.sh"] = ("clang",)
INTERPRETERS = {".py": sys.executable, ".sh": shutil.which("bash"), ".mjs": shutil.which("node")}


def command(name):
    interpreter = INTERPRETERS[Path(name).suffix]
    missing = [tool for tool in CHECKS[name] if not shutil.which(tool)]
    if not interpreter:
        missing.insert(0, {".sh": "bash", ".mjs": "node"}[Path(name).suffix])
    return [interpreter, str(ROOT / "scripts" / name)], missing


def run(name):
    arguments, missing = command(name)
    if missing:
        return name, None, f"requires {', '.join(missing)}"
    try:
        result = subprocess.run(arguments, cwd=ROOT, text=True, capture_output=True, timeout=TIMEOUT)
        return name, result.returncode, result.stdout + result.stderr
    except subprocess.TimeoutExpired:
        return name, 1, f"Timed out after {TIMEOUT} seconds"


with ThreadPoolExecutor(max_workers=2) as pool:
    results = list(pool.map(run, CHECKS))
strict = bool(os.environ.get("CI"))
failed = False
for name, status, output in results:
    if status is None:
        failed |= strict
        print(f"{'FAIL' if strict else 'SKIP'} {name} ({output})")
    else:
        failed |= status != 0
        print(f"{'PASS' if status == 0 else 'FAIL'} {name}")
        if status:
            print(output)
sys.exit(int(failed))
