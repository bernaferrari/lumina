#!/usr/bin/env python3
"""Real ephemeral DMG contents checks; no signing, credentials or app launch."""
import importlib.util
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

if sys.platform != "darwin" or not shutil.which("hdiutil"):
    print("SKIP: macOS hdiutil is required for real disk image fixtures")
    sys.exit(0)

spec = importlib.util.spec_from_file_location("macos_release", Path(__file__).with_name("macos-release.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


def create_image(source, destination):
    subprocess.run(["hdiutil", "create", "-quiet", "-srcfolder", str(source), "-format", "UDZO",
                    "-volname", "Lumina Release Fixture", str(destination)], check=True,
                   capture_output=True, text=True, timeout=60)


def rejected(app, image, message):
    try:
        release.verify_contents(app, image)
    except release.ReleaseError as error:
        if message not in str(error):
            raise AssertionError(f"Expected {message}, got {error}") from error
    else:
        raise AssertionError(f"The disk image gate accepted {message}")


with tempfile.TemporaryDirectory(prefix="lumina-real-image-fixture-") as folder:
    root = Path(folder).resolve()
    payload = root / "payload with spaces"
    app = payload / "Lumina.app"
    resources = app / "Contents/app/resources"
    resources.mkdir(parents=True)
    host = resources / "lumina-host-agent"
    host.write_bytes(b"This is fixture data, not an executable app.")
    (resources / "liblumina_ffi.dylib").write_bytes(b"Fixture native bytes")
    (resources / "link to library").symlink_to("liblumina_ffi.dylib")
    image = root / "Lumina fixture.dmg"
    create_image(payload, image)
    release.verify_contents(app, image)
    host.write_bytes(b"A different source revision")
    rejected(app, image, "different app")

    missing = root / "missing payload"
    missing.mkdir()
    (missing / "README").write_text("There is no app in this fixture")
    missing_image = root / "missing-app.dmg"
    create_image(missing, missing_image)
    rejected(app, missing_image, "expected app bundle")

    corrupt = root / "corrupt.dmg"
    corrupt.write_bytes(b"This is not a disk image.")
    rejected(app, corrupt, "hdiutil verify failed")

print("4 real DMG fixtures passed: matching bytes/symlink, mismatched app, missing app, corrupt image; mounts detached")
