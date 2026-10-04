#!/usr/bin/env python3
"""Explicit Developer ID signing and notarization gates; no credential setup."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import plistlib
import re
import subprocess
import sys
import tempfile
import uuid


class ReleaseError(RuntimeError):
    pass


def run(arguments):
    result = subprocess.run(arguments, check=False, capture_output=True, text=True)
    if result.returncode:
        raise ReleaseError(f"{Path(arguments[0]).name} {arguments[1]} failed: {result.stderr.strip() or result.stdout.strip()}")
    return result.stdout or result.stderr


def developer_identity(identity):
    identity = identity.strip()
    if not identity or identity == "-":
        raise ReleaseError("A Developer ID Application certificate name is required; ad-hoc signing is not a release identity.")
    prefix = "Developer ID Application:"
    if identity == prefix:
        raise ReleaseError("The Developer ID Application certificate name is empty.")
    if ":" in identity and not identity.startswith(prefix):
        raise ReleaseError("Use a Developer ID Application certificate, not an Apple Development or App Store certificate.")
    return identity if identity.startswith(prefix) else f"{prefix} {identity}"


def existing_file(path):
    path = Path(path).resolve()
    if not path.is_file():
        raise ReleaseError(f"Missing release file: {path}")
    return path


def signature(path, *, executable, expected_team=None):
    run(["codesign", "--verify", "--strict", str(path)])
    details = run(["codesign", "--display", "--verbose=4", str(path)])
    if not re.search(r"^Authority=Developer ID Application: .+", details, re.MULTILINE):
        raise ReleaseError(f"{path.name} is not signed with Developer ID Application.")
    team = re.search(r"^TeamIdentifier=([A-Z0-9]{10})$", details, re.MULTILINE)
    if not team or (expected_team and team[1] != expected_team):
        raise ReleaseError(f"{path.name} has a missing or different Developer ID team.")
    if not re.search(r"^Timestamp=.+", details, re.MULTILINE):
        raise ReleaseError(f"{path.name} has no secure signing timestamp.")
    if executable and not re.search(r"^.*flags=.*\bruntime\b", details, re.MULTILINE):
        raise ReleaseError(f"{path.name} does not enable hardened runtime.")
    return team[1]


def bundle_fingerprint(app):
    digest = hashlib.sha256()
    for folder, directories, files in os.walk(app, followlinks=False):
        directories.sort()
        for name in sorted(directories + files):
            entry = Path(folder) / name
            digest.update(entry.relative_to(app).as_posix().encode() + b"\0")
            if entry.is_symlink():
                digest.update(b"link\0" + os.readlink(entry).encode() + b"\0")
            elif entry.is_dir():
                digest.update(b"directory\0")
            elif entry.is_file():
                digest.update(b"file\0")
                contents = hashlib.sha256()
                with entry.open("rb") as source:
                    for chunk in iter(lambda: source.read(1024 * 1024), b""):
                        contents.update(chunk)
                digest.update(contents.digest())
            else:
                raise ReleaseError(f"Unsupported app bundle entry: {entry}")
    return digest.hexdigest()


def verify_contents(app, dmg):
    """Inspect only a private, read-only mount and detach even on failed attach."""
    run(["hdiutil", "verify", str(dmg)])
    with tempfile.TemporaryDirectory(prefix="lumina-release-image-") as folder:
        mount = Path(folder).resolve() / "image"
        primary_error = None
        try:
            output = run(["hdiutil", "attach", "-readonly", "-nobrowse", "-noautoopen", "-plist",
                          "-mountpoint", str(mount), str(dmg)])
            try:
                mounted = plistlib.loads(output.encode())
                mountpoints = [Path(item["mount-point"]).resolve() for item in mounted.get("system-entities", [])
                               if "mount-point" in item]
            except (ValueError, TypeError, KeyError, AttributeError) as error:
                raise ReleaseError("The disk image returned an unreadable mount result.") from error
            if mount not in mountpoints:
                raise ReleaseError("The disk image was not attached at the requested private mount.")
            contained = mount / app.name
            if contained.is_symlink() or not contained.is_dir():
                raise ReleaseError("The disk image does not contain the expected app bundle.")
            if bundle_fingerprint(app) != bundle_fingerprint(contained):
                raise ReleaseError("The disk image contains a different app. Rebuild the DMG from this exact app image.")
        except Exception as error:
            primary_error = error
            raise
        finally:
            try:
                run(["hdiutil", "detach", str(mount)])
            except (ReleaseError, OSError) as error:
                if primary_error:
                    raise ReleaseError(f"{primary_error}; disk image cleanup also failed: {error}") from primary_error
                raise


def sign_native(host, library, identity, keychain=None):
    identity = developer_identity(identity)
    native_files = [existing_file(host), existing_file(library)]
    # Resolve every input before mutating either staged copy.
    keychain = existing_file(keychain) if keychain else None
    for native in native_files:
        arguments = ["codesign", "--force", "--timestamp", "--options", "runtime", "--sign", identity]
        if keychain:
            arguments += ["--keychain", str(keychain)]
        run(arguments + [str(native)])
    team = signature(native_files[0], executable=True)
    signature(native_files[1], executable=True, expected_team=team)


def verify_signatures(app, dmg, expected_team=None):
    app, dmg = Path(app).resolve(), existing_file(dmg)
    if not app.is_dir() or app.suffix != ".app" or dmg.suffix != ".dmg":
        raise ReleaseError("Supply the packaged .app directory and .dmg file.")
    run(["codesign", "--verify", "--deep", "--strict", str(app)])
    team = signature(app, executable=True, expected_team=expected_team)
    # Compose flattens appResourcesRootDir/common into this directory.
    resources = app / "Contents/app/resources"
    for name in ("lumina-host-agent", "liblumina_ffi.dylib"):
        signature(existing_file(resources / name), executable=True, expected_team=team)
    signature(dmg, executable=False, expected_team=team)
    verify_contents(app, dmg)
    return app, dmg, team


def verify_ticket(app, dmg):
    run(["xcrun", "stapler", "validate", str(dmg)])
    run(["spctl", "--assess", "--type", "open", "--context", "context:primary-signature", "--verbose=2", str(dmg)])
    run(["spctl", "--assess", "--type", "execute", "--verbose=2", str(app)])


def json_result(arguments):
    try:
        value = json.loads(run(arguments))
    except json.JSONDecodeError as error:
        raise ReleaseError("Apple returned an unreadable notarization result.") from error
    if not isinstance(value, dict):
        raise ReleaseError("Apple returned an unexpected notarization result.")
    return value


def notarize(app, dmg, profile, expected_team=None):
    profile = profile.strip()
    if not profile:
        raise ReleaseError("An existing notarytool keychain profile is required.")
    app, dmg, team = verify_signatures(app, dmg, expected_team)
    result = json_result(["xcrun", "notarytool", "submit", str(dmg), "--keychain-profile", profile,
                          "--wait", "--output-format", "json"])
    submission = result.get("id")
    try:
        valid_submission = isinstance(submission, str) and str(uuid.UUID(submission)) == submission.lower()
    except ValueError:
        valid_submission = False
    if not valid_submission:
        raise ReleaseError("Apple did not return a valid notarization submission ID.")
    log = json_result(["xcrun", "notarytool", "log", submission, "--keychain-profile", profile])
    issues = log.get("issues") or []
    if not isinstance(issues, list):
        raise ReleaseError("Apple returned an unexpected notarization log.")
    if result.get("status") != "Accepted" or log.get("status") != "Accepted":
        errors = [str(issue.get("message", "Unknown notarization issue")) for issue in issues if isinstance(issue, dict)]
        raise ReleaseError("Notarization was not accepted. " + "; ".join(errors))
    run(["xcrun", "stapler", "staple", str(dmg)])
    verify_ticket(app, dmg)
    receipt = {"schema": "lumina.macos-notarization/v1", "status": "Accepted", "submission_id": submission,
               "team_id": team, "artifact": dmg.name, "sha256": hashlib.sha256(dmg.read_bytes()).hexdigest(),
               "warnings": [issue.get("message", "") for issue in issues if isinstance(issue, dict)]}
    receipt_path = dmg.with_suffix(".notarization.json")
    receipt_path.write_text(json.dumps(receipt, indent=2) + "\n")
    return receipt_path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    native = actions.add_parser("sign-native", help="Sign staged copies before Compose seals the app")
    native.add_argument("--host", required=True)
    native.add_argument("--library", required=True)
    native.add_argument("--identity", required=True)
    native.add_argument("--keychain")
    for name in ("verify", "notarize"):
        action = actions.add_parser(name, help="Verify release gates" if name == "verify" else "Submit using an existing profile, staple and verify")
        action.add_argument("--app", required=True)
        action.add_argument("--dmg", required=True)
        action.add_argument("--team-id")
        if name == "notarize":
            action.add_argument("--keychain-profile", required=True)
    args = parser.parse_args()
    if sys.platform != "darwin":
        parser.error("The release gate must run on macOS with Xcode command-line tools installed.")
    try:
        if args.action == "sign-native":
            sign_native(args.host, args.library, args.identity, args.keychain)
            print("Staged native signatures verified.")
        elif args.action == "notarize":
            print(notarize(args.app, args.dmg, args.keychain_profile, args.team_id))
        else:
            app, dmg, _ = verify_signatures(args.app, args.dmg, args.team_id)
            verify_ticket(app, dmg)
            print("Developer ID signatures, notarization ticket and Gatekeeper assessments passed.")
    except (ReleaseError, OSError) as error:
        parser.exit(1, f"macOS release gate failed: {error}\n")


if __name__ == "__main__":
    main()
