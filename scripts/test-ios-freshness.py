#!/usr/bin/env python3
"""A same-API old binary must fail even when its copied headers are current."""
import os
import plistlib
from pathlib import Path
import subprocess
import tempfile

repo = Path(__file__).resolve().parent.parent
with tempfile.TemporaryDirectory(prefix="lumina-ios-freshness-") as folder:
    root = Path(folder)
    (root / "gradle.properties").write_text("lumina.version=0.1.0-SNAPSHOT\nlumina.nativeAbi=uniffi-0.32\n")
    sources = root / "Sources"
    sources.mkdir()
    (sources / "lumina_ffi.swift").write_text("// current bindings\n")
    (sources / "lumina_ffiFFI.h").write_text("// same API\n")
    framework = root / "Runtime.xcframework"
    framework.mkdir()
    libraries = []
    binaries = []
    for identifier, variant in (("ios-arm64", None), ("ios-arm64-simulator", "simulator")):
        headers = framework / identifier / "Headers"
        headers.mkdir(parents=True)
        for p in sources.iterdir():
            (headers / p.name).write_bytes(p.read_bytes())
        binary = headers.parent / "liblumina_ffi.a"
        binary.write_bytes(b"ffi_lumina_ffi_uniffi_contract_version\0lumina-native-identity/v1|current|0.1.0|uniffi-0.32\0")
        binaries.append(binary)
        item = dict(LibraryIdentifier=identifier, LibraryPath="liblumina_ffi.a", SupportedPlatform="ios", SupportedArchitectures=["arm64"])
        if variant:
            item["SupportedPlatformVariant"] = variant
        libraries.append(item)
    (framework / "Info.plist").write_bytes(plistlib.dumps(dict(AvailableLibraries=libraries)))
    env = dict(os.environ, LUMINA_SOURCE_REVISION="current", LUMINA_BUILD_ID="0.1.0", LUMINA_ABI_ID="uniffi-0.32")
    cmd = ["bash", str(repo / "scripts/check-ios-artifact.sh"), "--root", str(root), "--source-dir", str(sources), "--xcframework", str(framework)]
    subprocess.run(cmd, env=env, check=True, capture_output=True)
    binaries[0].write_bytes(binaries[0].read_bytes().replace(b"|current|", b"|old|"))
    result = subprocess.run(cmd, env=env, capture_output=True, text=True)
    assert result.returncode != 0, "same-API stale native binary passed freshness gate"
    assert "stale source/build/ABI" in result.stderr
print("iOS binary freshness regression passed")
