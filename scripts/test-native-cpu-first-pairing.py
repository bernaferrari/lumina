#!/usr/bin/env python3
"""First-enrollment fixtures plus opt-in isolated real-host export regressions.

LUMINA_PAIRING_TEST_HOST selects a built host for the production-format tests.
Those tests use temporary file keys/authority, with no systemd, network or GPU.
"""
import base64
import contextlib
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest
from urllib.parse import parse_qsl, urlencode, urlsplit
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("native_install", Path(__file__).with_name("setup-native-cpu.py"))
installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(installer)


class FirstPairingTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="lumina-first-pairing-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.source = self.root / "payload"
        self.source.mkdir()
        for name in ("lumina-host-agent", "lumina-cpu-launch"):
            path = self.source / name
            path.write_bytes(b"fixture only")
            path.chmod(0o755)
        self.home = self.root / "home"
        self.data = self.home / ".local/share/lumina/native-cpu"
        self.state = self.data / "state"
        self.unit = self.home / ".config/systemd/user" / installer.SERVICE
        self.processes = self.root / "proc"
        self.active = self.enabled = self.fail_export = self.fail_restart = False
        self.bad_scopes = self.bad_certificate = False
        self.compact_export = False
        self.compact_mutation = None
        self.export_calls = []
        self.cert = b"fixture-only-certificate"
        self.secret = "fixture-only-device-credential"
        for context in (patch.dict(os.environ, XDG_DATA_HOME=str(self.home / ".local/share"), XDG_CONFIG_HOME=str(self.home / ".config")),
                        patch.object(installer, "expected_release_version", return_value="0.1.0"),
                        patch.object(installer.subprocess, "run", side_effect=self.run_subprocess),
                        patch.object(installer, "ctl", side_effect=self.ctl),
                        patch.object(installer, "PROC_ROOT", self.processes),
                        patch.object(installer.time, "sleep", lambda _: None)):
            context.start()
            self.addCleanup(context.stop)

    def run_subprocess(self, arguments, **kwargs):
        if "--version" in arguments:
            return subprocess.CompletedProcess(arguments, 0, b"lumina-host-agent 0.1.0\n")
        if "--probe-cpu-encoder" in arguments:
            return subprocess.CompletedProcess(arguments, 0, b"lumina-cpu-encoder-ready/v1\n")
        if "--export-pairing" not in arguments:
            return subprocess.CompletedProcess(arguments, 0, b"")
        self.export_calls.append(arguments)
        if self.fail_export:
            raise subprocess.CalledProcessError(1, arguments, output=self.secret.encode())
        def value(flag):
            inline = next((argument[len(flag) + 1:] for argument in arguments if argument.startswith(flag + "=")), None)
            return inline if inline is not None else str(arguments[arguments.index(flag) + 1])
        state = Path(value("--trust-store")).parent
        identity = Path(value("--identity-dir"))
        identity.mkdir(parents=True, exist_ok=True)
        (identity / "host-cert.der").write_bytes(self.cert)
        (identity / "host-key.der").write_bytes(b"fixture-only-private-key")
        scopes = ["view", "input", "clipboard", "file_transfer"]
        if "--allow-app-launch" in arguments:
            scopes.append("app_launch")
        device_id = value("--pairing-device-id")
        (state / "trust.json").write_text(json.dumps({"devices": {device_id: {"credential": self.secret, "scopes": scopes}}}))
        profile = {"version": 1, "name": "Lumina Native", "address": value("--advertise-address"),
                   "certificate": base64.b64encode(self.cert).decode(), "credential": self.secret,
                   "deviceId": device_id, "deviceName": value("--pairing-device-name"), "permissions": scopes}
        if self.bad_scopes:
            profile["permissions"] = ["view", "input", "system"]
        if self.bad_certificate:
            profile["certificate"] = "unexpected certificate"
        encoded = base64.urlsafe_b64encode(json.dumps(profile).encode()).decode().rstrip("=")
        if self.compact_export:
            fields = {"n": profile["name"], "a": profile["address"],
                      "f": base64.urlsafe_b64encode(hashlib.sha256(self.cert).digest()).decode().rstrip("="),
                      "c": profile["credential"], "d": profile["deviceId"],
                      "p": ",".join(profile["permissions"])}
            if self.bad_certificate:
                fields["f"] = base64.urlsafe_b64encode(hashlib.sha256(b"different certificate").digest()).decode().rstrip("=")
            if self.compact_mutation:
                fields.update(self.compact_mutation)
            link = "lumina://pair?" + urlencode(fields)
        else:
            link = "lumina://host?data=" + encoded
        Path(value("--export-pairing")).write_text(link + "\n")
        return subprocess.CompletedProcess(arguments, 0, self.secret.encode())

    def ctl(self, *arguments, check=True):
        command = arguments[0]
        code, output = 0, b""
        if command == "is-active":
            code = 0 if self.active else 1
        elif command == "is-enabled":
            code, output = (0, b"enabled") if self.enabled else (1, b"disabled")
        elif command == "show":
            output = b"42"
        elif command in ("enable", "disable"):
            self.enabled = command == "enable"
        elif command == "stop":
            self.active = False
        elif command == "restart":
            if self.fail_restart:
                raise subprocess.CalledProcessError(1, arguments)
            self.active = True
            start = next(line for line in self.unit.read_text().splitlines() if line.startswith("ExecStart="))
            args = shlex.split(start.split("=", 1)[1])
            report = Path(args[args.index("--sharing-state") + 1])
            report.write_text(json.dumps({"pid": 42, "controlReady": True, "videoState": "initializing", "port": 4434}))
            report.chmod(0o600)
            process = self.processes / "42"
            process.mkdir(parents=True, exist_ok=True)
            (process / "exe").write_bytes(Path(args[1]).read_bytes())
        if check and code:
            raise subprocess.CalledProcessError(code, arguments)
        return subprocess.CompletedProcess(arguments, code, output)

    def install(self, **options):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            installer.install(self.source, "0.0.0.0:4434", pairing_address="omarchy:4434", **options)
        text = output.getvalue()
        self.assertNotIn(self.secret, text)
        self.assertNotIn("lumina://", text)
        return text

    def test_first_install_creates_private_per_device_invitation(self):
        text = self.install(viewer_name="My Mac")
        self.assertTrue(self.active)
        self.assertIn("fingerprint", text.lower())
        self.assertIn("clipboard", text)
        self.assertIn("--require-pairing", self.unit.read_text())
        self.assertNotIn("--device-password-file", self.unit.read_text())
        self.assertFalse((self.state / "credential").exists())
        invitation = self.state / "pairing.txt"
        self.assertTrue(invitation.exists())
        for file in self.state.rglob("*"):
            self.assertEqual(file.stat().st_mode & 0o777, 0o700 if file.is_dir() else 0o600)
        self.assertEqual(len(self.export_calls), 1)
        self.assertEqual(Path(self.export_calls[0][0]).name, "lumina-cpu-launch")
        self.assertNotIn("--allow-app-launch", self.export_calls[0])
        self.assertNotIn("--allow-system", self.export_calls[0])

    def test_current_compact_export_creates_a_private_first_invitation(self):
        self.compact_export = True
        self.install(viewer_name="My Mac")
        self.assertTrue((self.state / "pairing.txt").read_text().startswith("lumina://pair?"))
        self.assertTrue(self.active)

    def test_compact_export_rejects_identity_and_permission_mismatches(self):
        self.compact_export = True
        for mutation in ({"a": "different-host:4434"}, {"d": "different-device"},
                         {"p": "view,input,system"}, {"n": "Unexpected host"}):
            self.compact_mutation = mutation
            with self.subTest(field=next(iter(mutation))), self.assertRaises(installer.InstallationError):
                self.install()
            self.assertFalse(self.state.exists())
            self.assertFalse(self.unit.exists())
        self.compact_mutation = None
        self.bad_certificate = True
        with self.assertRaises(installer.InstallationError):
            self.install()
        self.assertFalse(self.state.exists())

    def test_retained_legacy_credential_is_preserved_but_never_used_by_service(self):
        self.state.mkdir(parents=True, mode=0o700)
        credential = self.state / "credential"
        credential.write_bytes(b"fixture-only-retained-shared-password\n")
        credential.chmod(0o600)
        identity = self.state / "identity"
        identity.mkdir(mode=0o700)
        certificate = identity / "host-cert.der"
        key = identity / "host-key.der"
        certificate.write_bytes(self.cert)
        key.write_bytes(b"fixture-only-retained-private-key")
        certificate.chmod(0o600)
        key.chmod(0o600)
        trust = self.state / "trust.json"
        trust.write_text(json.dumps({
            "schema": 1, "revision": 1, "host_certificate_b64": base64.b64encode(self.cert).decode(),
            "devices": {"legacy": {
                "device_id": "legacy", "display_name": "Retained shared-password device",
                "credential": "fixture-only-retained-shared-password", "credential_version": 1,
                "status": "active", "scopes": ["view", "input"], "created_at_ms": 1,
                "updated_at_ms": 1, "revoked_at_ms": None,
            }},
        }))
        trust.chmod(0o600)
        retained = {path: path.read_bytes() for path in (credential, trust, certificate, key)}
        with contextlib.redirect_stdout(io.StringIO()) as output:
            installer.install(self.source, "0.0.0.0:4434")
        self.assertNotIn("--device-password-file", self.unit.read_text())
        self.assertIn("--require-pairing", self.unit.read_text())
        self.assertEqual({path: path.read_bytes() for path in retained}, retained)
        self.assertEqual(self.export_calls, [])
        self.assertIn("new device invitation", output.getvalue())

    def test_fresh_loopback_install_also_requires_explicit_pairing(self):
        with self.assertRaises(installer.InstallationError):
            installer.install(self.source, "127.0.0.1:4434")
        self.assertFalse(self.data.exists())
        self.assertFalse(self.unit.exists())
        self.assertFalse(self.active or self.enabled)

    def test_public_cli_rejects_removed_credential_option_before_service_changes(self):
        with patch("sys.argv", ["setup-native-cpu.py", "--source-dir", str(self.source),
                                "--credential-file", str(self.root / "credential")]), \
                contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as failure:
            installer.main()
        self.assertEqual(failure.exception.code, 2)
        self.assertFalse(self.data.exists())
        self.assertFalse(self.unit.exists())

    def test_dry_run_explains_scopes_without_creating_authority(self):
        text = self.install(dry_run=True, allow_app_launch=True)
        preview = json.loads(text)
        self.assertEqual(preview["pairing_permissions"], ["view", "input", "clipboard", "file_transfer", "app_launch"])
        self.assertEqual(self.export_calls, [])
        self.assertFalse(self.data.exists())
        self.assertFalse(self.unit.exists())

    def test_explicit_app_launch_grant_and_custom_private_output(self):
        invitation = self.root / "private-output/invitation.txt"
        self.install(pairing_output=invitation, allow_app_launch=True)
        self.assertIn("--allow-app-launch", self.export_calls[0])
        self.assertEqual(invitation.stat().st_mode & 0o777, 0o600)
        self.assertEqual(invitation.parent.stat().st_mode & 0o777, 0o700)

    def test_retained_state_is_never_replaced(self):
        self.state.mkdir(parents=True)
        original = self.state / "trust.json"
        original.write_bytes(b"retained exact private trust")
        with self.assertRaises(installer.InstallationError):
            self.install()
        self.assertEqual(original.read_bytes(), b"retained exact private trust")
        self.assertEqual(self.export_calls, [])

    def test_export_failure_leaves_no_invitation_or_partial_authority(self):
        self.fail_export = True
        with self.assertRaises(installer.InstallationError):
            self.install()
        self.assertFalse(self.state.exists())
        self.assertFalse(self.unit.exists())
        self.assertFalse(self.active)

    def test_service_failure_rolls_back_only_new_authority(self):
        self.fail_restart = True
        with self.assertRaises(subprocess.CalledProcessError):
            self.install()
        self.assertFalse(self.state.exists())
        self.assertFalse(self.unit.exists())
        self.assertFalse(self.active)
        self.assertFalse(self.enabled)

    def test_existing_output_is_retained(self):
        invitation = self.root / "private-output/invitation.txt"
        invitation.parent.mkdir(mode=0o700)
        invitation.write_bytes(b"existing invitation")
        with self.assertRaises(installer.InstallationError):
            self.install(pairing_output=invitation)
        self.assertEqual(invitation.read_bytes(), b"existing invitation")
        self.assertFalse(self.state.exists())

    def test_unsafe_endpoint_never_creates_authority(self):
        for address in ("0.0.0.0:4434", "127.0.0.1:4434", "localhost:4434", "localhost.localdomain:4434", "0x7f000001:4434",
                        "[::1]:4434", "[::ffff:127.0.0.1]:4434", "omarchy:9999", "https://omarchy:4434", "12345:4434"):
            with self.subTest(address=address), self.assertRaises(installer.InstallationError):
                installer.install(self.source, "0.0.0.0:4434", pairing_address=address)
        self.assertFalse(self.state.exists())

    def test_malformed_certificate_or_scope_export_is_not_published(self):
        for flag in ("bad_scopes", "bad_certificate"):
            setattr(self, flag, True)
            with self.assertRaises(installer.InstallationError):
                self.install()
            self.assertFalse(self.state.exists())
            self.assertFalse(self.unit.exists())
            setattr(self, flag, False)

    def test_public_output_folder_is_rejected_before_enrollment(self):
        public = self.root / "public"
        public.mkdir(mode=0o755)
        with self.assertRaises(installer.InstallationError):
            self.install(pairing_output=public / "invitation.txt")
        self.assertEqual(self.export_calls, [])
        self.assertFalse(self.state.exists())

    def test_existing_service_outside_selected_state_is_not_touched(self):
        self.active = self.enabled = True
        with self.assertRaises(installer.InstallationError):
            self.install()
        self.assertTrue(self.active and self.enabled)
        self.assertEqual(self.export_calls, [])
        self.assertFalse(self.state.exists())

    def test_plain_update_retains_first_authority_and_invitation_exactly(self):
        self.install(allow_app_launch=True)
        authority = {path.relative_to(self.state): path.read_bytes() for path in self.state.rglob("*")
                     if path.is_file() and path.name != "sharing.json"}
        with contextlib.redirect_stdout(io.StringIO()):
            installer.install(self.source, "0.0.0.0:4434", allow_app_launch=True)
        self.assertEqual({path: (self.state / path).read_bytes() for path in authority}, authority)
        self.assertEqual(len(self.export_calls), 1)

    def test_metadata_failure_removes_only_new_published_invitation(self):
        write = installer.atomic_write
        def fail_metadata(path, data):
            if path.name == "install-metadata.json":
                raise OSError("fixture metadata failure")
            return write(path, data)
        output = self.root / "private-output/invitation.txt"
        with patch.object(installer, "atomic_write", side_effect=fail_metadata), self.assertRaises(OSError):
            self.install(pairing_output=output)
        self.assertFalse(output.exists())
        self.assertFalse(self.state.exists())
        self.assertFalse(self.active)

    def test_keyboard_interrupt_restores_service_and_removes_new_authority(self):
        ctl = self.ctl
        def interrupted(*arguments, **options):
            if arguments[0] == "restart":
                raise KeyboardInterrupt()
            return ctl(*arguments, **options)
        with patch.object(installer, "ctl", side_effect=interrupted), self.assertRaises(KeyboardInterrupt):
            self.install()
        self.assertFalse(self.state.exists())
        self.assertFalse(self.unit.exists())
        self.assertFalse(self.active)
        self.assertFalse(self.enabled)


@unittest.skipUnless(os.environ.get("LUMINA_PAIRING_TEST_HOST"), "set LUMINA_PAIRING_TEST_HOST to test a built production exporter")
class ProductionExportTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="lumina-pairing-production-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.source = self.root / "payload"
        self.source.mkdir(mode=0o700)
        binary = Path(os.environ["LUMINA_PAIRING_TEST_HOST"]).resolve()
        self.assertTrue(binary.is_file())
        (self.source / "lumina-host-agent").symlink_to(binary)
        launcher = self.source / "lumina-cpu-launch"
        launcher.write_text('#!/bin/sh\nexec "$@"\n')
        launcher.chmod(0o700)
        environment = patch.dict(os.environ, LUMINA_TRUST_KEY_STORE="file", LUMINA_TRUST_KEY_DIR=str(self.root / "keys"))
        environment.start()
        self.addCleanup(environment.stop)

    def invitation(self, name, app_launch=False):
        return installer.FirstInvitation(self.root / name, self.root / (name + ".service"),
                                         "192.0.2.20:4434", 4434, None, "Viewer with spaces Ω", app_launch)

    def test_actual_current_export_is_accepted_and_authorized(self):
        for app_launch in (False, True):
            invitation = self.invitation("launch" if app_launch else "default", app_launch)
            self.addCleanup(invitation.rollback)
            invitation.create(self.source)
            # This assertion checks the actual exporter, not a reconstructed
            # fixture pretending that the host still emits legacy JSON.
            self.assertTrue(invitation.profile.startswith(b"lumina://pair?"))
            invitation.publish()
            self.assertEqual(invitation.output.stat().st_mode & 0o777, 0o600)
            self.assertEqual(invitation.fingerprint, hashlib.sha256((invitation.state / "identity/host-cert.der").read_bytes()).hexdigest().upper())

    def test_actual_exports_reject_mismatched_and_ambiguous_fields(self):
        changes = {
            "address": ("a", "different-host:4434"),
            "device": ("d", "different-device"),
            "permissions": ("p", "view,input,system"),
            "certificate": ("f", base64.urlsafe_b64encode(hashlib.sha256(b"different certificate").digest()).decode().rstrip("=")),
            "host_name": ("n", "Different host"),
            "credential": ("c", "fixture-only-wrong-credential"),
            "blank_pin": ("f", ""),
        }
        real_run = subprocess.run
        for name in (*changes, "duplicate", "extra", "missing", "invalid_encoding"):
            invitation = self.invitation(name)
            checked = []
            def run(arguments, **kwargs):
                if "--check-pairing" in arguments:
                    checked.append(True)
                result = real_run(arguments, **kwargs)
                if "--export-pairing" in arguments:
                    path = Path(arguments[arguments.index("--export-pairing") + 1])
                    raw = path.read_text().strip()
                    self.assertTrue(raw.startswith("lumina://pair?"))
                    fields = parse_qsl(urlsplit(raw).query, keep_blank_values=True)
                    if name in changes:
                        key, value = changes[name]
                        fields = [(field, value if field == key else original) for field, original in fields]
                    elif name == "duplicate":
                        fields.append(("d", invitation.device_id))
                    elif name == "extra":
                        fields.append(("x", "unexpected"))
                    elif name == "missing":
                        fields = [(key, value) for key, value in fields if key != "f"]
                    changed = "lumina://pair?" + urlencode(fields)
                    if name == "invalid_encoding":
                        changed = changed.replace("n=Lumina+Native", "n=%ZZ")
                    path.write_text(changed + "\n")
                return result
            try:
                with self.subTest(field=name), patch.object(subprocess, "run", side_effect=run), self.assertRaises(installer.PairingError):
                    invitation.create(self.source)
                self.assertFalse(invitation.output.exists())
                if name == "credential":
                    # A structurally valid foreign credential is denied by the
                    # real host's encrypted trust check, not only URI parsing.
                    self.assertEqual(checked, [True])
                else:
                    self.assertEqual(checked, [])
            finally:
                invitation.rollback()
            self.assertFalse(invitation.state.exists())


if __name__ == "__main__":
    unittest.main()
