#!/usr/bin/env python3
"""Verify the native source stamp against a real, disposable Git checkout."""

from pathlib import Path
import subprocess
import sys
import tempfile


script = Path(__file__).with_name("native-source-identity.py").resolve()
with tempfile.TemporaryDirectory(prefix="lumina-native-identity-") as directory:
    checkout = Path(directory)

    def git(*args):
        return subprocess.check_output(("git", "-C", directory, *args), text=True)

    def identity(*args):
        return subprocess.check_output((sys.executable, str(script), directory, *args)).strip()

    git("init", "-q", "-b", "test-native-identity")
    (checkout / "rust/fixture/src").mkdir(parents=True)
    (checkout / "rust/fixture/Cargo.toml").write_text('[package]\nname = "fixture"\n')
    source = checkout / "rust/fixture/src/lib.rs"
    source.write_text("pub const VALUE: usize = 1;\n")
    ios_sources = checkout / "shared/engine/lumina-ffi-ios/Sources"
    ios_sources.mkdir(parents=True)
    generated = ios_sources / "lumina_ffi.swift"
    generated.write_text("// generated binding\n")
    bridge = ios_sources / "LuminaFfiBridge.swift"
    bridge.write_text("// handwritten bridge\n")
    (checkout / ".gitignore").write_text("/rust/target/\n")
    git("add", ".")
    git("-c", "user.name=Fixture", "-c", "user.email=fixture@localhost",
        "-c", "commit.gpgSign=false", "commit", "-qm", "Fixture")
    head = git("rev-parse", "HEAD").strip().encode()
    assert identity("--require-clean") == head
    watched = identity("--watch-paths").split(b"\0")
    assert any(path.endswith(b"/refs/heads/test-native-identity") for path in watched)
    assert any(path.endswith(b"/rust/fixture/src") for path in watched)

    target = checkout / "rust/target"
    target.mkdir()
    (target / "ignored.so").write_bytes(b"generated artifact")
    assert identity() == head
    generated.write_text("// regenerated binding\n")
    (ios_sources / "lumina_ffiFFI.h").write_text("// generated header\n")
    assert identity() == head
    bridge.write_text("// updated handwritten bridge\n")
    assert identity().startswith(head + b"-dirty-")
    git("restore", str(bridge.relative_to(checkout)))

    source.write_text("pub const VALUE: usize = 2;\n")
    changed = identity()
    assert changed.startswith(head + b"-dirty-")
    source.write_text("pub const VALUE: usize = 3;\n")
    assert identity() != changed
    source.unlink()
    assert identity() not in {head, changed}
    git("restore", "rust/fixture/src/lib.rs")

    added = checkout / "rust/fixture/src/new.rs"
    added.write_text("pub const UNTRACKED: bool = true;\n")
    assert identity().startswith(head + b"-dirty-")
    rejected = subprocess.run((sys.executable, str(script), directory, "--require-clean"), capture_output=True)
    assert rejected.returncode != 0
    assert b"clean checkout" in rejected.stderr

print("Native source identity checks passed.")
