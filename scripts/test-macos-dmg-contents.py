#!/usr/bin/env python3
"""Real ephemeral DMG contents checks; no signing, credentials or app launch.

Without arguments, builds fixture disk images and checks the release gate's accept/reject
behaviour. With --app and --dmg, verifies a real package instead (the PR-time macOS packaging
dry run): the DMG holds exactly that app, the native host and engine are bundled, and the
app's code signature (ad hoc with --expect-adhoc) is valid.
"""
import argparse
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


def verify_package(app, image, expect_adhoc):
    app, image = Path(app).resolve(), Path(image).resolve()
    resources = app / "Contents/app/resources"
    for name in ("lumina-host-agent", "liblumina_ffi.dylib"):
        if not (resources / name).is_file():
            raise AssertionError(f"The packaged app is missing {name} in {resources}")
    release.verify_contents(app, image)
    subprocess.run(["codesign", "--verify", "--deep", "--strict", "--verbose=2", str(app)], check=True)
    details = subprocess.run(["codesign", "--display", "--verbose=4", str(app)], check=True,
                             capture_output=True, text=True)
    described = details.stdout + details.stderr
    if expect_adhoc and "Signature=adhoc" not in described:
        raise AssertionError("Expected an ad hoc signature for a credential-free package:\n" + described)
    print(f"Verified {image.name}: contains {app.name} byte for byte, bundles the native host and engine, "
          f"{'ad hoc ' if expect_adhoc else ''}signature valid")


parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
parser.add_argument("--app", help="packaged Lumina.app to compare against the disk image")
parser.add_argument("--dmg", help="disk image produced from --app")
parser.add_argument("--expect-adhoc", action="store_true", help="require an ad hoc (credential-free) signature")
arguments = parser.parse_args()
if bool(arguments.app) != bool(arguments.dmg):
    parser.error("--app and --dmg are used together")
if arguments.app:
    verify_package(arguments.app, arguments.dmg, arguments.expect_adhoc)
    sys.exit(0)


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
