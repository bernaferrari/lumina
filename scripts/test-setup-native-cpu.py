#!/usr/bin/env python3
"""Installer lifecycle tests. Fake launchers do not validate GPU isolation."""
import contextlib
import base64
import hashlib
import io
import importlib.util
import json
import os
from pathlib import Path
import tempfile
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("native_install", Path(__file__).with_name("setup-native-cpu.py"))
installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(installer)

with tempfile.TemporaryDirectory(prefix="lumina-native-installer-") as directory:
    root = Path(directory)
    home = root / "home $literal %specifier"
    home.mkdir()
    source = root / "payload"
    source.mkdir()
    version = (Path(__file__).resolve().parent.parent / "gradle.properties").read_text().split("lumina.version=", 1)[1].splitlines()[0].removesuffix("-SNAPSHOT")
    binary = source / "lumina-host-agent"
    binary.write_text(f"#!/bin/sh\nif [ \"$1\" = \"--probe-cpu-encoder\" ]; then echo lumina-cpu-encoder-ready/v1; else echo 'lumina-host-agent {version}'; fi\n")
    launcher = source / "lumina-cpu-launch"
    launcher.write_text('#!/bin/sh\nexec "$@"\n')
    binary.chmod(0o755)
    launcher.chmod(0o755)
    credential = root / "credential"
    credential.write_text("fixture-only-credential")
    credential.chmod(0o600)
    commands = root / "commands"
    commands.mkdir()
    ctl = commands / "systemctl"
    ctl.write_text('''#!/usr/bin/env python3
import json, os, shlex, sys
from pathlib import Path
path=Path(os.environ["SERVICE_STATE"])
state=json.loads(path.read_text()) if path.exists() else {"active":False,"enabled":False}
command=sys.argv[2]
if command=="is-active": sys.exit(0 if state["active"] else 1)
if command=="is-enabled":
 print("enabled" if state["enabled"] else "disabled"); sys.exit(0 if state["enabled"] else 1)
if command=="show": print(42); sys.exit(0)
if command=="enable": state["enabled"]=True
if command=="disable":
 state["enabled"]=False
 if "--now" in sys.argv: state["active"]=False
if command=="stop": state["active"]=False
if command=="restart":
 marker=Path(os.environ.get("FAIL_ONCE", "/nonexistent/unused"))
 if os.environ.get("FAIL_ONCE") and not marker.exists(): marker.touch(); sys.exit(1)
 state["active"]=True
 unit=Path(os.environ["UNIT_PATH"]).read_text()
 line=next(line for line in unit.splitlines() if line.startswith("ExecStart="))
 args=shlex.split(line.split("=",1)[1].replace("%%","%").replace("$$","$"))
 process=Path(os.environ["PROC_ROOT"])/"42"
 process.mkdir(parents=True,exist_ok=True)
 (process/"exe").write_bytes(b"stale build" if os.environ.get("MISMATCH_RUNTIME") else Path(args[1]).read_bytes())
 report=Path(args[args.index("--sharing-state")+1])
 report.write_text(json.dumps({"pid":42,"controlReady":True,"port":4434,"videoState":os.environ.get("VIDEO_STATE","initializing")}))
path.write_text(json.dumps(state))
''')
    ctl.chmod(0o755)
    validator = commands / "systemd-analyze"
    validator.write_text("#!/bin/sh\nexit 0\n")
    validator.chmod(0o755)
    unit = home / ".config/systemd/user" / installer.SERVICE
    env = dict(HOME=str(home), XDG_DATA_HOME=str(home / ".local/share"), XDG_CONFIG_HOME=str(home / ".config"),
               PATH=f"{commands}:{os.environ['PATH']}", SERVICE_STATE=str(root / "service.json"), UNIT_PATH=str(unit), PROC_ROOT=str(root / "proc"))
    with patch.dict(os.environ, env), patch.object(installer.time, "sleep", lambda _: None), patch.object(installer, "PROC_ROOT", root / "proc"):
        installer.install(source, "0.0.0.0:4434", dry_run=True, pairing_address="omarchy:4434")
        assert not unit.exists()
        try:
            installer.install(source, "0.0.0.0:4434")
            raise AssertionError("anonymous LAN installation accepted")
        except ValueError:
            pass
        state = home / ".local/share/lumina/native-cpu/state"
        identity = state / "identity"
        identity.mkdir(parents=True, mode=0o700)
        state.chmod(0o700)
        certificate = b"fixture-only-retained-certificate"
        (identity / "host-cert.der").write_bytes(certificate)
        (identity / "host-key.der").write_bytes(b"fixture-only-retained-key")
        (state / "credential").write_bytes(credential.read_bytes())
        (state / "trust.json").write_text(json.dumps({
            "schema": 1, "revision": 1, "host_certificate_b64": base64.b64encode(certificate).decode(),
            "devices": {"paired-fixture": {
                "device_id": "paired-fixture", "display_name": "Fixture viewer",
                "credential": "fixture-only-independent-device-credential", "credential_version": 1,
                "scopes": ["view", "input", "clipboard", "file_transfer"], "status": "active",
                "created_at_ms": 1, "updated_at_ms": 1, "revoked_at_ms": None,
            }},
        }))
        authority = {file: file.read_bytes() for file in state.rglob("*") if file.is_file()}
        for file in authority:
            file.chmod(0o600)
        installer.install(source, "0.0.0.0:4434")
        previous = unit.read_bytes()
        assert b"--require-pairing" in previous and b"--device-password-file" not in previous
        assert b"$$literal %%specifier" in previous
        assert b"--codec\" \"h264" in previous and b"lumina-cpu-launch" in previous
        assert b'"--encoder" "cpu"' in previous
        assert b"Restart=on-failure" in previous
        assert b"--no-nearby" in previous
        with contextlib.redirect_stdout(io.StringIO()) as output:
            installer.install(source, "0.0.0.0:4434", nearby=True, dry_run=True)
        assert json.loads(output.getvalue())["nearby"] is True
        assert unit.read_bytes() == previous, "Nearby preview must not restart the service"
        installer.install(source, "0.0.0.0:4434", nearby=True)
        assert b"--no-nearby" not in unit.read_bytes(), "Nearby opt-in must advertise the retained native identity"
        metadata = json.loads((home / ".local/share/lumina/native-cpu/install-metadata.json").read_text())
        assert metadata["nearby"] is True
        installer.install(source, "0.0.0.0:4434")
        assert unit.read_bytes() == previous
        assert b"--allow-app-launch" not in previous
        assert b'"--cursor-mode" "embedded"' in previous
        assert installer.verify_runtime(source)["pid"] == 42
        installed = next((home / ".local/share/lumina/native-cpu/releases").iterdir()) / binary.name
        installed_bytes = installed.read_bytes()
        installed.write_bytes(installed_bytes + b"\n# altered installed payload\n")
        try:
            try:
                installer.install(source, "0.0.0.0:4434")
                raise AssertionError("altered installed payload accepted as the selected source")
            except installer.InstallationError as error:
                assert "differs" in str(error)
        finally:
            installed.write_bytes(installed_bytes)
        with patch.dict(os.environ, MISMATCH_RUNTIME="1"):
            try:
                installer.install(source, "0.0.0.0:4434")
                raise AssertionError("stale running executable accepted")
            except installer.InstallationError as error:
                assert "differs" in str(error)
            assert unit.read_bytes() == previous
            try:
                installer.verify_runtime(source)
                raise AssertionError("mismatched acceptance runtime verified")
            except installer.InstallationError:
                pass
        installer.install(source, "0.0.0.0:4434", cursor_mode="local")
        assert b'"--cursor-mode" "local"' in unit.read_bytes()
        metadata = json.loads((home / ".local/share/lumina/native-cpu/install-metadata.json").read_text())
        assert metadata["cursor_mode"] == "local"
        local_unit = unit.read_bytes()
        try:
            installer.install(source, "0.0.0.0:4434", cursor_mode="unsupported")
            raise AssertionError("unsupported cursor mode accepted")
        except ValueError:
            pass
        assert unit.read_bytes() == local_unit
        installer.install(source, "0.0.0.0:4434", allow_app_launch=True)
        assert b"--allow-app-launch" in unit.read_bytes()
        assert b"--allow-system-actions" not in unit.read_bytes()
        assert b"--allow-theme-actions" not in unit.read_bytes()
        assert b"--allow-power-actions" not in unit.read_bytes()
        installer.install(source, "0.0.0.0:4434")
        assert unit.read_bytes() == previous
        assert (state / "credential").read_bytes() == credential.read_bytes()
        assert (state / "credential").stat().st_mode & 0o777 == 0o600
        installer.install(source, "0.0.0.0:4434")
        assert {file: file.read_bytes() for file in authority} == authority
        for active in (True, False):
            (root / "service.json").write_text(json.dumps({"active":active,"enabled":active}))
            marker = root / f"failed-{active}"
            with patch.dict(os.environ, FAIL_ONCE=str(marker)):
                try:
                    installer.install(source, "0.0.0.0:4434")
                    raise AssertionError("startup failure accepted")
                except Exception as error:
                    assert type(error).__name__ == "CalledProcessError"
            assert unit.read_bytes() == previous
            assert json.loads((root / "service.json").read_text()) == {"active":active,"enabled":active}
            assert {file: file.read_bytes() for file in authority} == authority
        with patch.dict(os.environ, VIDEO_STATE="failed"):
            try:
                installer.install(source, "0.0.0.0:4434")
                raise AssertionError("failed capture health accepted")
            except ValueError:
                pass
        assert unit.read_bytes() == previous
        binary.write_text(f"#!/bin/sh\nif [ \"$1\" = \"--probe-cpu-encoder\" ]; then exit 1; else echo 'lumina-host-agent {version}'; fi\n")
        service_before = (root / "service.json").read_bytes()
        try:
            installer.install(source, "0.0.0.0:4434")
            raise AssertionError("CPU-less host accepted")
        except installer.InstallationError:
            pass
        assert unit.read_bytes() == previous
        assert (root / "service.json").read_bytes() == service_before
        binary.write_text("#!/bin/sh\necho 'lumina-host-agent 999.0.0'\n")
        try:
            installer.install(source, "0.0.0.0:4434")
            raise AssertionError("wrong version accepted")
        except ValueError:
            pass
        assert unit.read_bytes() == previous
        installer.uninstall()
        assert not unit.exists()
        assert {file: file.read_bytes() for file in authority} == authority
        assert not (state.parent / "releases").exists()
    for value in ("path\nExecStart=bad", "path\r", "a\x00b"):
        try:
            installer.quote(value)
            raise AssertionError("control character accepted")
        except ValueError:
            pass
    # A downloaded bundle has no source tree or release-metadata.sh. Require
    # its complete version/hash contract before executing either supplied file.
    packaged = root / "standalone"
    packaged.mkdir()
    metadata = packaged / "release-metadata.json"
    manifest = packaged / "native-cpu-manifest.json"
    metadata.write_text(json.dumps({"schema": "lumina.release-metadata/v1", "version": version}))
    contract = {"schema": "lumina.native-cpu-bundle/v1", "version": version,
                "artifacts": {file.name: hashlib.sha256(file.read_bytes()).hexdigest() for file in (binary, launcher)}}
    manifest.write_text(json.dumps(contract))
    with patch.object(installer, "__file__", str(packaged / "setup-native-cpu.py")):
        assert installer.expected_release_version(source) == version
        for malformed in ({}, dict(contract, version="999.0.0"), dict(contract, artifacts=list(contract["artifacts"])),
                          dict(contract, artifacts={"../../unexpected": "a" * 64})):
            manifest.write_text(json.dumps(malformed))
            try:
                installer.expected_release_version(source)
                raise AssertionError("invalid packaged contract accepted")
            except installer.InstallationError:
                pass
        manifest.write_text(json.dumps(contract))
        binary.write_bytes(binary.read_bytes() + b"\n# changed\n")
        with patch.object(installer.subprocess, "run", side_effect=AssertionError("changed payload was executed")):
            try:
                installer.install(source, "127.0.0.1:4434", dry_run=True)
                raise AssertionError("changed packaged payload accepted")
            except installer.InstallationError:
                pass
        manifest.unlink()
        try:
            installer.expected_release_version(source)
            raise AssertionError("missing packaged manifest accepted")
        except installer.InstallationError:
            pass
print("Native CPU installer checks passed: retained trust, literal paths, version/auth/hash gates, active/inactive rollback, uninstall retention")
