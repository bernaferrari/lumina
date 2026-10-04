#!/usr/bin/env python3
"""Offline command-boundary tests; no credentials, Apple upload or real signing."""
import importlib.util
import json
from pathlib import Path
import plistlib
import shutil
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("macos_release", Path(__file__).with_name("macos-release.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)
TEAM = "ABC1234567"
SUBMISSION = "12345678-1234-1234-1234-123456789abc"


class MacReleaseTests(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory(prefix="lumina-mac-release-")
        self.addCleanup(self.folder.cleanup)
        root = Path(self.folder.name).resolve() / "release with spaces"
        self.app = root / "Lumina.app"
        self.resources = self.app / "Contents/app/resources"
        self.resources.mkdir(parents=True)
        self.host = self.resources / "lumina-host-agent"
        self.library = self.resources / "liblumina_ffi.dylib"
        self.dmg = root / "Lumina.dmg"
        for artifact in (self.host, self.library, self.dmg):
            artifact.write_bytes(b"offline fixture")
        self.commands = []
        self.details = {}
        self.submit = {"id": SUBMISSION, "status": "Accepted"}
        self.log = {"status": "Accepted", "issues": None}
        self.failure = None
        self.contained_app = "matching"
        self.mount_result = None

    def tool(self, arguments):
        self.commands.append(arguments)
        if self.failure and self.failure(arguments):
            raise release.ReleaseError("fixture command rejected")
        if arguments[:2] == ["codesign", "--display"]:
            return self.details.get(arguments[-1],
                f"flags=0x10000(runtime)\nAuthority=Developer ID Application: Example ({TEAM})\n"
                f"TeamIdentifier={TEAM}\nTimestamp=Oct 4, 2026 at 12:00:00\n")
        if arguments[:3] == ["xcrun", "notarytool", "submit"]:
            return self.submit if isinstance(self.submit, str) else json.dumps(self.submit)
        if arguments[:3] == ["xcrun", "notarytool", "log"]:
            return json.dumps(self.log)
        if arguments[:2] == ["hdiutil", "attach"]:
            mount = Path(arguments[arguments.index("-mountpoint") + 1])
            mount.mkdir()
            if self.contained_app != "missing":
                shutil.copytree(self.app, mount / self.app.name)
                if self.contained_app == "different":
                    (mount / self.app.name / "Contents/app/resources/lumina-host-agent").write_bytes(b"another signed revision")
            return self.mount_result if self.mount_result is not None else plistlib.dumps({"system-entities": [{"mount-point": str(mount)}]}).decode()
        return ""

    def notarize(self, **kwargs):
        with patch.object(release, "run", side_effect=self.tool):
            return release.notarize(self.app, self.dmg, "existing-profile", **kwargs)

    def test_native_signing_uses_explicit_identity_hardened_runtime_timestamp_and_optional_keychain(self):
        keychain = self.host.parent / "release.keychain-db"
        keychain.write_bytes(b"not a real keychain")
        with patch.object(release, "run", side_effect=self.tool):
            release.sign_native(self.host, self.library, "Example (ABC1234567)", keychain)
        signed = [command for command in self.commands if "--sign" in command]
        self.assertEqual(len(signed), 2)
        for command in signed:
            self.assertIn("--timestamp", command)
            self.assertEqual(command[command.index("--options") + 1], "runtime")
            self.assertEqual(command[command.index("--sign") + 1], "Developer ID Application: Example (ABC1234567)")
            self.assertEqual(command[command.index("--keychain") + 1], str(keychain))

    def test_missing_native_input_fails_before_signing_either_copy(self):
        self.library.unlink()
        with patch.object(release, "run", side_effect=self.tool), self.assertRaises(release.ReleaseError):
            release.sign_native(self.host, self.library, "Example")
        self.assertEqual(self.commands, [])

    def test_ad_hoc_or_wrong_certificate_type_is_rejected_before_any_command(self):
        for identity in ("", "   ", "-", "Apple Development: Example", "3rd Party Mac Developer Application: Example"):
            with self.subTest(identity=identity), patch.object(release, "run", side_effect=self.tool):
                with self.assertRaises(release.ReleaseError):
                    release.sign_native(self.host, self.library, identity)
        self.assertEqual(self.commands, [])

    def test_full_developer_id_name_is_not_double_prefixed(self):
        identity = "Developer ID Application: Example (ABC1234567)"
        self.assertEqual(release.developer_identity(identity), identity)

    def test_accepted_notarization_staples_verifies_and_receipts_final_bytes(self):
        receipt = self.notarize(expected_team=TEAM)
        data = json.loads(receipt.read_text())
        self.assertEqual(data["status"], "Accepted")
        self.assertEqual(data["team_id"], TEAM)
        self.assertEqual(data["sha256"], release.hashlib.sha256(self.dmg.read_bytes()).hexdigest())
        submit_index = next(i for i, command in enumerate(self.commands) if command[:3] == ["xcrun", "notarytool", "submit"])
        self.assertEqual(self.commands[submit_index], ["xcrun", "notarytool", "submit", str(self.dmg), "--keychain-profile", "existing-profile", "--wait", "--output-format", "json"])
        self.assertGreater(next(i for i, command in enumerate(self.commands) if command[:3] == ["xcrun", "stapler", "staple"]), submit_index)
        self.assertEqual(self.commands[-1][-1], str(self.app))
        self.assertNotIn("existing-profile", receipt.read_text())
        self.assertFalse(any("--password" in command or "store-credentials" in command for command in self.commands))

    def test_empty_profile_fails_before_signature_or_network_tools(self):
        with patch.object(release, "run", side_effect=self.tool), self.assertRaises(release.ReleaseError):
            release.notarize(self.app, self.dmg, " ")
        self.assertEqual(self.commands, [])

    def test_invalid_submission_fetches_log_but_never_staples_or_creates_receipt(self):
        self.submit["status"] = "Invalid"
        self.log = {"status": "Invalid", "issues": [{"message": "Unsigned native library", "severity": "error"}]}
        with self.assertRaisesRegex(release.ReleaseError, "Unsigned native library"):
            self.notarize()
        self.assertTrue(any(command[:3] == ["xcrun", "notarytool", "log"] for command in self.commands))
        self.assertFalse(any("stapler" in command for command in self.commands))
        self.assertFalse(self.dmg.with_suffix(".notarization.json").exists())

    def test_malformed_submission_or_mismatched_log_cannot_pass(self):
        for result in ("not json", [], {"status": "Accepted"}, {"id": "invalid", "status": "Accepted"}):
            self.submit = result
            with self.subTest(result=result), self.assertRaises(release.ReleaseError):
                self.notarize()
        self.submit = {"id": SUBMISSION, "status": "Accepted"}
        self.log["status"] = "Invalid"
        with self.assertRaises(release.ReleaseError):
            self.notarize()

    def test_unsigned_ad_hoc_wrong_team_or_unhardened_native_prevents_upload(self):
        valid = self.tool(["codesign", "--display", "--verbose=4", str(self.host)])
        for details in (valid.replace("Authority=Developer ID Application: Example (ABC1234567)\n", ""),
                        valid.replace(TEAM, "DEF1234567"), valid.replace("(runtime)", "(none)"),
                        valid.replace("Timestamp=Oct 4, 2026 at 12:00:00\n", "")):
            self.commands = []
            self.details[str(self.host)] = details
            with self.subTest(details=details), self.assertRaises(release.ReleaseError):
                self.notarize()
            self.assertFalse(any("notarytool" in command for command in self.commands))

    def test_unsigned_dmg_or_expected_team_mismatch_prevents_upload(self):
        self.details[str(self.dmg)] = "Signature=adhoc\nTeamIdentifier=not set\n"
        with self.assertRaises(release.ReleaseError):
            self.notarize()
        self.details.clear()
        with self.assertRaises(release.ReleaseError):
            self.notarize(expected_team="ZZZ1234567")
        self.assertFalse(any("notarytool" in command for command in self.commands))

    def test_failed_staple_validation_or_gatekeeper_produces_no_success_receipt(self):
        for stage in ("staple", "validate", "spctl"):
            self.failure = lambda command: command[0] == "spctl" if stage == "spctl" else command[:3] == ["xcrun", "stapler", stage]
            with self.subTest(stage=stage), self.assertRaises(release.ReleaseError):
                self.notarize()
            self.assertFalse(self.dmg.with_suffix(".notarization.json").exists())

    def test_read_only_verification_never_signs_submits_or_staples(self):
        with patch.object(release, "run", side_effect=self.tool):
            app, dmg, team = release.verify_signatures(self.app, self.dmg, TEAM)
            release.verify_ticket(app, dmg)
        self.assertEqual(team, TEAM)
        self.assertFalse(any("--sign" in command or "notarytool" in command or "staple" in command for command in self.commands))

    def test_different_or_missing_contained_app_never_uploads_and_always_detaches(self):
        for contents in ("different", "missing"):
            self.contained_app = contents
            self.commands = []
            with self.subTest(contents=contents), self.assertRaises(release.ReleaseError):
                self.notarize()
            self.assertEqual(self.commands[-1][:2], ["hdiutil", "detach"])
            self.assertFalse(any("notarytool" in command for command in self.commands))

    def test_attach_error_and_malformed_mount_result_always_attempt_detach(self):
        self.failure = lambda command: command[:2] == ["hdiutil", "attach"]
        with self.assertRaises(release.ReleaseError):
            self.notarize()
        self.assertEqual(self.commands[-1][:2], ["hdiutil", "detach"])
        self.failure = None
        for output in ("not a plist", plistlib.dumps({"system-entities": []}).decode()):
            self.mount_result = output
            with self.subTest(output=output), self.assertRaises(release.ReleaseError):
                self.notarize()
            self.assertEqual(self.commands[-1][:2], ["hdiutil", "detach"])

    def test_detach_failure_prevents_upload_and_receipt(self):
        self.failure = lambda command: command[:2] == ["hdiutil", "detach"]
        with self.assertRaises(release.ReleaseError):
            self.notarize()
        self.assertFalse(any("notarytool" in command for command in self.commands))
        self.assertFalse(self.dmg.with_suffix(".notarization.json").exists())


if __name__ == "__main__":
    unittest.main()
