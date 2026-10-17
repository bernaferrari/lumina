#!/usr/bin/env python3
"""Check that VERSION is ready to tag: release metadata agrees and CHANGELOG.md has a dated entry.

Usage: scripts/check-release-version.py VERSION [--notes FILE] [--root DIR]

With --notes, the body of that CHANGELOG.md entry is written to FILE (the GitHub release notes).
Observation only: it never edits files, creates tags or contacts the network.
"""
import argparse
import re
import subprocess
import sys
from pathlib import Path

STABLE = re.compile(r"(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)")


def release_notes(changelog: str, version: str) -> str:
    """Return the body of the dated `## [VERSION] - YYYY-MM-DD` entry, or raise ValueError."""
    heading = re.compile(rf"(?m)^## \[{re.escape(version)}\] - (\d{{4}}-\d{{2}}-\d{{2}})[ \t]*$")
    match = heading.search(changelog)
    if not match:
        raise ValueError(f'CHANGELOG.md needs a dated "## [{version}] - YYYY-MM-DD" entry')
    rest = changelog[match.end():]
    end = re.search(r"(?m)^## \[|^\[[^\]]+\]: ", rest)
    body = (rest[: end.start()] if end else rest).strip()
    if not body:
        raise ValueError(f"CHANGELOG.md entry for {version} is empty")
    return body + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("version")
    parser.add_argument("--notes", type=Path, help="write the changelog entry body here")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    args = parser.parse_args()

    if not STABLE.fullmatch(args.version):
        print(f"FAIL: {args.version!r} is not a stable X.Y.Z version", file=sys.stderr)
        return 1
    metadata = subprocess.run(
        ["bash", str(args.root / "scripts/release-metadata.sh"), "--root", str(args.root), "--version-only"],
        text=True,
        capture_output=True,
    )
    if metadata.returncode != 0:
        print(metadata.stderr or metadata.stdout, file=sys.stderr, end="")
        return 1
    committed = metadata.stdout.strip()
    if committed != args.version:
        print(f"FAIL: committed release metadata is {committed}, not {args.version}", file=sys.stderr)
        return 1
    try:
        notes = release_notes((args.root / "CHANGELOG.md").read_text(encoding="utf-8"), args.version)
    except (OSError, ValueError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1
    if args.notes:
        args.notes.write_text(notes, encoding="utf-8")
    print(f"release {args.version} is ready to tag as v{args.version}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
