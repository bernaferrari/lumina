#!/usr/bin/env python3
"""Hermetic checks for scripts/check-release-version.py (the tag-driven release gate)."""
import importlib.util
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CHECKER = ROOT / "scripts/check-release-version.py"
VERSION_SOURCES = [
    "gradle.properties",
    "rust/Cargo.toml",
    "shared/engine/lumina-ffi-ios/LuminaFfi.podspec",
    "shared/engine/LuminaEngine.podspec",
    "app/web/extension/manifest.json",
    "app/android/build.gradle.kts",
    "scripts/release-metadata.sh",
]

spec = importlib.util.spec_from_file_location("check_release_version", CHECKER)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


def expect_error(text, version, fragment):
    try:
        module.release_notes(text, version)
    except ValueError as error:
        assert fragment in str(error), error
    else:
        raise AssertionError(f"expected an error mentioning {fragment!r}")


changelog = """# Changelog

## [Unreleased]

## [1.2.3] - 2026-10-16

### Added

- Something users can do.

## [1.2.2] - 2026-09-01

- Older.

[Unreleased]: https://example.invalid/compare/v1.2.3...HEAD
[1.2.3]: https://example.invalid/releases/tag/v1.2.3
"""
assert module.release_notes(changelog, "1.2.3") == "### Added\n\n- Something users can do.\n"
assert module.release_notes(changelog, "1.2.2") == "- Older.\n"
expect_error(changelog, "1.2.4", "dated")
expect_error("## [1.2.3] - Unreleased\n\n- x\n", "1.2.3", "dated")
expect_error("## [1.2.3] - 2026-10-16\n\n## [1.2.2] - 2026-09-01\n- y\n", "1.2.3", "empty")
# A version that merely starts with the requested one is a different release.
expect_error("## [1.2.30] - 2026-10-16\n\n- z\n", "1.2.3", "dated")

with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    for relative in VERSION_SOURCES:
        (root / relative).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / relative, root / relative)
    current = subprocess.check_output(
        ["bash", str(ROOT / "scripts/release-metadata.sh"), "--root", str(root), "--version-only"], text=True
    ).strip()

    def run(*args):
        return subprocess.run(
            [sys.executable, str(CHECKER), *args, "--root", str(root)], text=True, capture_output=True
        )

    (root / "CHANGELOG.md").write_text(f"## [{current}] - 2026-10-16\n\n- Ready.\n", encoding="utf-8")
    notes = root / "notes.md"
    result = run(current, "--notes", str(notes))
    assert result.returncode == 0, result.stderr
    assert notes.read_text(encoding="utf-8") == "- Ready.\n"

    mismatch = run("99.0.0")
    assert mismatch.returncode == 1 and "not 99.0.0" in mismatch.stderr, mismatch.stderr
    assert run("v" + current).returncode == 1, "tags are passed without the v prefix"

    (root / "CHANGELOG.md").write_text(f"## [{current}] - Unreleased\n\n- Pending.\n", encoding="utf-8")
    undated = run(current)
    assert undated.returncode == 1 and "dated" in undated.stderr, undated.stderr

print("check-release-version tests passed")
