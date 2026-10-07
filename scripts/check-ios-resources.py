#!/usr/bin/env python3
"""Verify the current transitive Compose resources in an iOS stage or app."""
import argparse
import hashlib
import json
import stat
from pathlib import Path


def files(root: Path) -> dict[str, str]:
    if root.is_symlink() or not root.is_dir():
        raise ValueError(f"Missing resource directory: {root}")
    result = {}
    for path in sorted(root.rglob("*")):
        mode = path.lstat().st_mode
        if path.is_symlink():
            raise ValueError(f"Resource symlink is unsupported: {path}")
        if stat.S_ISDIR(mode):
            continue
        if not stat.S_ISREG(mode):
            raise ValueError(f"Resource is not a regular file: {path}")
        result[str(path.relative_to(root))] = hashlib.sha256(path.read_bytes()).hexdigest()
    return result


def verify(target: str, copied: Path) -> dict:
    repo = Path(__file__).resolve().parent.parent
    expected = files(repo / "shared/ui/build/generated/compose/resourceGenerator/assembledResources"
                     / f"{target}Main/composeResources")
    aggregate = files(repo / "app/ios/build/kotlin-multiplatform-resources/aggregated-resources"
                      / target / "composeResources")
    if not expected or not any(name.endswith(".cvr") for name in expected):
        raise ValueError("Current UI strings are missing; build the target resource tasks first")
    for name, digest in expected.items():
        if aggregate.get(name) != digest:
            raise ValueError(f"Aggregate contains a missing or stale UI resource: {name}")
    for font in ("jetbrains_mono_regular.ttf", "jetbrains_mono_bold.ttf"):
        name = f"com.lumina.ui.res/font/{font}"
        original = repo / "shared/ui/src/commonMain/composeResources/font" / font
        if expected.get(name) != hashlib.sha256(original.read_bytes()).hexdigest():
            raise ValueError(f"Current UI font is missing or stale: {font}")
    if files(copied) != aggregate:
        raise ValueError("Packaged Compose resources differ from the current target aggregate")
    return {"target": target, "resources": len(aggregate), "current_ui_resources": len(expected)}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=("iosSimulatorArm64", "iosArm64"))
    parser.add_argument("resources", type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(verify(args.target, args.resources)))
    except (OSError, ValueError) as failure:
        parser.exit(1, f"iOS resources: {failure}\n")
