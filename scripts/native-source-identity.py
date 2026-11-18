#!/usr/bin/env python3
"""Compute the same native-input identity for Cargo, Gradle and packaging."""

from pathlib import Path
import argparse
import hashlib
import os
import stat
import subprocess
import sys


INPUTS = (
    ".gitignore",
    "gradle.properties",
    "rust",
    "shared/engine/lumina-ffi-ios/Sources",
    # UniFFI rewrites these from the compiled Rust crate. Hashing its output
    # would immediately invalidate the binary that generated it.
    ":(exclude)shared/engine/lumina-ffi-ios/Sources/lumina_ffi.swift",
    ":(exclude)shared/engine/lumina-ffi-ios/Sources/lumina_ffiFFI.h",
    ":(exclude)shared/engine/lumina-ffi-ios/Sources/lumina_ffiFFI.modulemap",
    "shared/engine/lumina-ffi-ios/LuminaFfi.podspec",
    "scripts/android-ndk-env.sh",
    "scripts/bindgen-kotlin.sh",
    "scripts/build-libvpx-mobile.sh",
    "scripts/build-opus-mobile.sh",
    "scripts/build-rust-mobile.sh",
    "scripts/build-rust.sh",
    "scripts/mobile-codec-cache.sh",
    "scripts/native-build-env.sh",
    "scripts/native-source-identity.py",
    "scripts/patches",
)


def git(root, *args):
    return subprocess.check_output(("git", "-C", str(root), *args))


def paths(output):
    return {path for path in output.split(b"\0") if path}


def add_field(digest, value):
    digest.update(len(value).to_bytes(8, "big"))
    digest.update(value)


def source_identity(root):
    revision = git(root, "rev-parse", "--verify", "HEAD").decode("ascii").strip()
    changed = paths(git(root, "diff", "--name-only", "--no-renames", "-z", "HEAD", "--", *INPUTS))
    changed |= paths(git(root, "ls-files", "--others", "--exclude-standard", "-z", "--", *INPUTS))
    if not changed:
        return revision

    digest = hashlib.sha256()
    for name in sorted(changed):
        add_field(digest, name)
        source = root / os.fsdecode(name)
        try:
            mode = source.lstat().st_mode
        except FileNotFoundError:
            add_field(digest, b"removed")
            continue
        if stat.S_ISLNK(mode):
            add_field(digest, b"symlink")
            add_field(digest, os.fsencode(os.readlink(source)))
            continue
        if not stat.S_ISREG(mode):
            raise ValueError(f"Unsupported native build input: {source}")
        add_field(digest, b"executable" if mode & stat.S_IXUSR else b"file")
        content = hashlib.sha256()
        with source.open("rb") as stream:
            while chunk := stream.read(128 * 1024):
                content.update(chunk)
        add_field(digest, content.digest())
    return f"{revision}-dirty-{digest.hexdigest()[:32]}"


def watched_paths(root):
    tracked = paths(git(root, "ls-files", "--cached", "--others", "--exclude-standard", "-z", "--", *INPUTS))
    watched = {root / os.fsdecode(path) for path in tracked if (root / os.fsdecode(path)).exists()}
    # Watch source directories for newly added files without traversing native
    # target directories or generated bindings each time Cargo runs.
    for crate in (root / "rust").glob("*/Cargo.toml"):
        for name in ("src", "examples", "tests"):
            directory = crate.parent / name
            if directory.is_dir():
                watched.add(directory)
    ref = subprocess.run(("git", "-C", str(root), "symbolic-ref", "-q", "HEAD"), check=False, capture_output=True)
    git_paths = ["HEAD", "index", "packed-refs"]
    if ref.returncode == 0:
        git_paths.append(os.fsdecode(ref.stdout.rstrip(b"\n")))
    for name in git_paths:
        path = root / os.fsdecode(git(root, "rev-parse", "--git-path", name).rstrip(b"\n"))
        if path.exists():
            watched.add(path)
    return sorted(watched)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--watch-paths", action="store_true")
    parser.add_argument("--require-clean", action="store_true")
    args = parser.parse_args()
    root = args.root.resolve()
    if args.require_clean and git(root, "status", "--porcelain=v1", "--untracked-files=all"):
        parser.error("Release candidates require a clean checkout.")
    if args.watch_paths:
        for path in watched_paths(root):
            sys.stdout.buffer.write(os.fsencode(path) + b"\0")
        return
    print(source_identity(root))


if __name__ == "__main__":
    main()
