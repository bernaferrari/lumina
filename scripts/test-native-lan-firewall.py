#!/usr/bin/env python3
"""Exercise the actual firewall-only CLI against a disposable UFW executable."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
import tempfile
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("native_install", Path(__file__).with_name("setup-native-cpu.py"))
installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(installer)


def cli(*args, uid=0):
    output, errors = io.StringIO(), io.StringIO()
    with patch.object(sys, "argv", ["setup-native-cpu.py", *args]), patch.object(installer.os, "geteuid", lambda: uid), \
            contextlib.redirect_stdout(output), contextlib.redirect_stderr(errors):
        try:
            installer.main()
        except SystemExit as error:
            return error.code, output.getvalue(), errors.getvalue()
    return 0, output.getvalue(), errors.getvalue()


with tempfile.TemporaryDirectory(prefix="lumina-lan-firewall-") as directory:
    root = Path(directory)
    policy = root / "firewall.json"
    policy.write_text(json.dumps({"active": False, "existing_rule": "retained", "commands": []}))
    ufw = root / "ufw"
    ufw.write_text('''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
path = Path(os.environ["FIREWALL_FIXTURE"])
state = json.loads(path.read_text())
if "--force" in sys.argv[1:]:
    print("ERROR: Invalid syntax", file=sys.stderr)
    sys.exit(1)
if os.environ.get("FIREWALL_FAIL"):
    print("fixture-private-child-output", file=sys.stderr)
    sys.exit(1)
state["commands"].append(sys.argv[1:])
path.write_text(json.dumps(state))
''')
    ufw.chmod(0o755)
    env = {"PATH": f"{root}:{os.environ['PATH']}", "FIREWALL_FIXTURE": str(policy), "HOME": str(root / "home")}
    with patch.dict(os.environ, env):
        original = policy.read_bytes()
        code, output, errors = cli("--configure-lan-from", "192.168.0.209", "--bind", "192.168.0.169:4434", "--dry-run", uid=1000)
        assert code == 0 and not errors
        preview = json.loads(output)
        assert preview["command"] == ["ufw", "allow", "in", "proto", "udp", "from", "192.168.0.209",
                                      "to", "192.168.0.169", "port", "4434", "comment", "lumina-native-lan"]
        assert policy.read_bytes() == original

        for source in ("8.8.8.8", "100.107.85.3", "127.0.0.1", "169.254.1.2", "198.18.0.1", "192.168.0.0/24", "0.0.0.0/0", "omarchy", "192.168.0.209; touch /tmp/unsafe"):
            code, _, _ = cli("--configure-lan-from", source)
            assert code == 1, source
            assert policy.read_bytes() == original
        code, _, errors = cli("--configure-lan-from", "192.168.0.209", uid=1000)
        assert code == 1 and "administrator" in errors
        assert policy.read_bytes() == original

        for extra in (("--source-dir", str(root)), ("--verify-running",), ("--uninstall",), ("--audio",), ("--nearby",)):
            assert cli("--configure-lan-from", "192.168.0.209", *extra)[0] == 2
            assert policy.read_bytes() == original
        code, _, errors = cli("--source-dir", str(root))
        assert code == 1 and "desktop account" in errors
        assert policy.read_bytes() == original

        code, _, errors = cli("--configure-lan-from", "192.168.0.209", "--bind", "192.168.0.169:4434")
        assert code == 0 and not errors
        state = json.loads(policy.read_text())
        assert state["commands"] == [preview["command"][1:]]
        assert state["active"] is False and state["existing_rule"] == "retained"
        assert not (root / "home").exists(), "Firewall setup must not create a root-owned service or identity"

        for bind in ("0.0.0.0:0", "0.0.0.0:65536", "0.0.0.0:bad", "[::]:4434"):
            assert cli("--configure-lan-from", "192.168.0.209", "--bind", bind)[0] == 1
        assert cli("--configure-lan-from", "fd12::20", "--bind", "[::]:4434", "--dry-run")[0] == 0
        retained = policy.read_bytes()
        with patch.dict(os.environ, FIREWALL_FAIL="1"):
            code, output, errors = cli("--configure-lan-from", "192.168.0.209")
            assert code == 1 and "existing rules were retained" in errors
            assert "fixture-private-child-output" not in output + errors
        assert policy.read_bytes() == retained

print("Native LAN firewall CLI passed: scoped UDP client, private numeric addresses, preview, privilege boundary, no service mutation, retained policy, redacted failure")
