#!/usr/bin/env python3
"""Package a Compose app image with jpackage's supported resource overrides.

The packaging JDK's templates are retained so version-specific installer behavior
is preserved. No user MIME defaults or Windows UserChoice values are changed.
"""

import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parent.parent
UPGRADE_UUID = "b6dd662c-6f7e-4a55-bf8f-e1703ee6bd51"


def jdk_template(java_home: Path, name: str) -> str:
    module = java_home / "jmods/jdk.jpackage.jmod"
    with zipfile.ZipFile(module) as archive:
        entry = f"classes/jdk/jpackage/internal/resources/{name}"
        try:
            return archive.read(entry).decode("utf-8")
        except KeyError as error:
            raise ValueError(f"Packaging JDK does not contain the required {name} template") from error


def validate_packaging_jdk(java_home: Path) -> None:
    release = (java_home / "release").read_text(encoding="utf-8")
    version = re.search(r'^JAVA_VERSION="([0-9]+)(?:\.|\")', release, re.MULTILINE)
    if not version or int(version.group(1)) != 21:
        raise ValueError("Invitation installers require JDK 21; review resource overrides before changing the packaging JDK")


def linux_desktop(template: str) -> str:
    if template.count("Exec=APPLICATION_LAUNCHER") != 1 or template.count("DESKTOP_MIMES") != 1:
        raise ValueError("Packaging JDK desktop template changed; review invitation override")
    return template.replace("Exec=APPLICATION_LAUNCHER", "Exec=APPLICATION_LAUNCHER %u").replace(
        "DESKTOP_MIMES", "MimeType=x-scheme-handler/lumina;"
    )


def windows_installer(template: str, invitation: str) -> str:
    feature = '<ComponentGroupRef Id="FileAssociations"/>'
    if template.count(feature) != 1 or template.count("</Product>") != 1:
        raise ValueError("Packaging JDK WiX template changed; review invitation override")
    # Our user registry entries require a per-user install. Refuse accidental
    # system-wide use of this resource even if a future caller changes arguments.
    invitation = '<Condition Message="Lumina invitation registration requires a per-user install">NOT ALLUSERS</Condition>\n' + invitation
    return template.replace(feature, feature + '\n      <ComponentRef Id="LuminaInvitationCapabilities"/>').replace(
        "</Product>", invitation + "\n</Product>"
    )


def resolve_java_home(explicit: str | None) -> Path:
    configured = explicit or os.environ.get("JAVA_HOME")
    if configured:
        return Path(configured).resolve()
    command = shutil.which("jpackage")
    if not command:
        raise ValueError("Set JAVA_HOME to the JDK used to create the Compose app image")
    return Path(command).resolve().parent.parent


def package(platform: str, image: Path, destination: Path, version: str, java_home: Path) -> None:
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise ValueError("Desktop installer version must have three numeric components")
    validate_packaging_jdk(java_home)
    suffix = ".exe" if platform == "windows" else ""
    launcher = image / ("Lumina.exe" if platform == "windows" else "bin/Lumina")
    if not launcher.is_file():
        raise ValueError("Compose app image has no Lumina launcher")
    jpackage = java_home / f"bin/jpackage{suffix}"
    if not jpackage.is_file():
        raise ValueError("Packaging JDK has no jpackage executable")
    destination.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="lumina-invitation-resources-") as folder:
        resources = Path(folder)
        if platform == "linux":
            (resources / "Lumina.desktop").write_text(linux_desktop(jdk_template(java_home, "template.desktop")), encoding="utf-8")
            options = ["--linux-shortcut", "--linux-package-name", "lumina", "--linux-app-category", "Network"]
            kind = "deb"
        else:
            invitation = (ROOT / "app/desktop/distribution/windows-invitation.xml").read_text(encoding="utf-8")
            (resources / "main.wxs").write_text(windows_installer(jdk_template(java_home, "main.wxs"), invitation), encoding="utf-8")
            options = ["--win-per-user-install", "--win-menu", "--win-upgrade-uuid", UPGRADE_UUID]
            kind = "msi"
        subprocess.run([
            str(jpackage), "--type", kind, "--name", "Lumina", "--app-version", version,
            "--description", "Lumina Remote Desktop", "--vendor", "Lumina",
            "--app-image", str(image.resolve()), "--dest", str(destination.resolve()),
            "--resource-dir", str(resources), *options,
        ], check=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--platform", required=True, choices=("linux", "windows"))
    parser.add_argument("--app-image", required=True, type=Path)
    parser.add_argument("--output-dir", required=True, type=Path)
    parser.add_argument("--version", required=True)
    parser.add_argument("--java-home")
    args = parser.parse_args()
    try:
        package(args.platform, args.app_image, args.output_dir, args.version, resolve_java_home(args.java_home))
    except (OSError, ValueError, zipfile.BadZipFile) as error:
        parser.exit(1, f"Desktop invitation packaging failed: {error}\n")


if __name__ == "__main__":
    main()
