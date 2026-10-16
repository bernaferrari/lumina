#!/usr/bin/env python3
"""Exercise the artifact CLI against real JNI binaries, including safe mutations.

Requires: both current Android JNI libraries (arm64-v8a, x86_64) in
shared/engine/src/androidMain/jniLibs plus generated Kotlin bindings, and
llvm-readelf/readelf. Runs in the CI Android job after cross-compilation, next
to scripts/check-android-jni.sh; not part of scripts/test-workflows.py.
"""

import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[1]
JNI = ROOT / "shared/engine/src/androidMain/jniLibs"
CHECK = ROOT / "scripts/check-android-jni.sh"
ABIS = ("arm64-v8a", "x86_64")
IDENTITY = re.compile(rb"lumina-native-identity/v1\|([^|\x00]+)\|([^|\x00]+)\|([^|\x00]+)\x00")
CRITICAL = b"uniffi_lumina_ffi_fn_method_nativehostinputadmission_is_current"


def check(identity, directory=JNI):
    env = os.environ.copy()
    env.update(
        LUMINA_SOURCE_REVISION=identity[0],
        LUMINA_BUILD_ID=identity[1],
        LUMINA_ABI_ID=identity[2],
        LUMINA_ANDROID_JNI_ROOT=str(directory),
    )
    return subprocess.run([str(CHECK)], env=env, capture_output=True, text=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mismatch-only", action="store_true")
    args = parser.parse_args()
    identities = []
    for abi in ABIS:
        content = (JNI / abi / "liblumina_ffi.so").read_bytes()
        stamps = {match.groups() for match in IDENTITY.finditer(content)}
        assert len(stamps) == 1, f"{abi} must contain one exact native identity"
        identities.append(tuple(part.decode() for part in stamps.pop()))
    assert identities[0] == identities[1], "JNI ABI libraries describe different source builds"
    identity = identities[0]
    result = check((identity[0] + "-wrong-source", identity[1], identity[2]))
    assert result.returncode != 0, "Artifact checker accepted a mismatched source identity"
    if args.mismatch_only:
        print("Real JNI wrong-source identity rejection PASS")
        return
    result = check(identity)
    assert result.returncode == 0, result.stdout + result.stderr
    with tempfile.TemporaryDirectory(prefix="lumina-jni-artifact-") as temporary:
        directory = Path(temporary)
        for abi in ABIS:
            (directory / abi).mkdir()
            content = (JNI / abi / "liblumina_ffi.so").read_bytes()
            assert CRITICAL in content, f"{abi} lacks current owned admission API"
            # Preserve the actual ELF and identity; remove only a required export
            # from disposable copies. Nothing is loaded or installed from them.
            changed = content.replace(CRITICAL, CRITICAL[:-1] + b"x")
            (directory / abi / "liblumina_ffi.so").write_bytes(changed)
        result = check(identity, directory)
        assert result.returncode != 0, "Artifact checker accepted a missing owned admission export"
    print("Real JNI two-ABI identity/API gate PASS: current binaries accepted; mismatched source and missing export rejected")


if __name__ == "__main__":
    main()
