#!/usr/bin/env python3
"""Verify manifest-discovered component constructors in the packaged DEX files."""
import argparse
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import xml.etree.ElementTree as ET


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    args = parser.parse_args()
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
               or Path.home() / "Library/Android/sdk")
    analyzer = shutil.which("apkanalyzer")
    if not analyzer:
        analyzer = next((str(path) for path in sorted(sdk.glob("cmdline-tools/*/bin/apkanalyzer"))
                         if os.access(path, os.X_OK)), None)
    if not analyzer:
        parser.exit(1, "error: Android SDK apkanalyzer is required to verify component registrars\n")
    environment = dict(os.environ)
    if sdk.is_dir():
        # Homebrew's command-line tools can live outside the SDK containing
        # build-tools. Point their SDK resolver at the SDK used by this build.
        environment["APKANALYZER_OPTS"] = (
            environment.get("APKANALYZER_OPTS", "")
            + " " + shlex.quote(f"-Dcom.android.sdklib.toolsdir={sdk}/cmdline-tools/latest")
        )

    def analyze(*arguments):
        result = subprocess.run([analyzer, *arguments, str(args.apk)],
                                text=True, capture_output=True, env=environment, timeout=60)
        if result.returncode:
            parser.exit(1, f"error: APK component verification failed: {result.stderr.strip()}\n")
        return result.stdout

    manifest = ET.fromstring(analyze("manifest", "print"))
    android = "{http://schemas.android.com/apk/res/android}"
    prefix = "com.google.firebase.components:"
    registrars = {
        item.get(android + "name")[len(prefix):]
        for item in manifest.iter("meta-data")
        if item.get(android + "name", "").startswith(prefix)
        and item.get(android + "value") == "com.google.firebase.components.ComponentRegistrar"
    }
    for registrar in sorted(registrars):
        code = analyze("dex", "code", "--class", registrar, "--method", "<init>()V")
        if not re.search(r"^\.method\b[^\n]*\bpublic\b[^\n]* <init>\(\)V$", code, re.MULTILINE):
            parser.exit(1, f"error: {registrar} has no public no-argument constructor in APK\n")
    print(f"verified APK manifest component constructors: {len(registrars)} registrars")


if __name__ == "__main__":
    main()
