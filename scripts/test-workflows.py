#!/usr/bin/env python3
"""Run isolated installer, packaging and resource regressions without live hosts.

Artifact tests needing a compiled JNI library, JVM probe or native renderer remain
in their build jobs; they cannot honestly be counted as passes by this gate.
"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
NAMES = [
    "test-analyze-stage-trace.py", "test-demo-relay.py", "test-host-updates.py",
    "test-ios-freshness.py", "test-macos-release.py", "test-native-cpu-first-pairing.py",
    "test-native-lan-firewall.py", "test-omarchy-menu.py", "test-omarchy-readiness.py",
    "test-package-desktop-invitations.py", "test-package-desktop.py",
    "test-package-native-cpu-host.py", "test-platform-resources.py",
    "test-setup-native-cpu.py", "test-setup-omarchy.py", "test-setup-sunshine-cpu.py",
    "test-support-bundle.py", "test-previous-appcast.py", "test-release-installer.py",
]
if sys.platform == "darwin":
    NAMES.append("test-macos-dmg-contents.py")

def run(name):
    try:
        result = subprocess.run([sys.executable, str(ROOT / "scripts" / name)],
                                cwd=ROOT, text=True, capture_output=True, timeout=180)
        return name, result.returncode, result.stdout + result.stderr
    except subprocess.TimeoutExpired:
        return name, 1, "Timed out after 180 seconds"

with ThreadPoolExecutor(max_workers=2) as pool:
    results = list(pool.map(run, NAMES))
for name, status, output in results:
    print(f"{'PASS' if status == 0 else 'FAIL'} {name}")
    if status:
        print(output)
sys.exit(any(status for _, status, _ in results))
