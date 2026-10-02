#!/usr/bin/env python3
"""Installer lifecycle regression; fixture launchers do not test GPU isolation."""
from pathlib import Path
import json
import os
import subprocess
import tempfile

script = Path(__file__).with_name("setup-sunshine-cpu.py").resolve()
with tempfile.TemporaryDirectory(prefix="lumina-cpu-installer-") as temp:
    root = Path(temp)
    home = root / "home $literal %specifier"
    home.mkdir()
    source = root / "source"
    (source / "build-shm").mkdir(parents=True)
    state = source / "run-shm"
    state.mkdir()
    (source / "build-shm/sunshine").write_text("#!/bin/sh\n# SUNSHINE_WLR_SHM\nexit 0\n")
    (source / "no-gpu-launch").write_text('#!/bin/sh\nexec "$@"\n')
    for file in (source / "build-shm/sunshine", source / "no-gpu-launch"):
        file.chmod(0o755)
    (state / "sunshine.conf").write_text(f"encoder = software\ncapture = wlr\nfile_state = {state}/sunshine_state.json\n")
    (state / "sunshine_state.json").write_text('{"paired":"retained"}')
    commands = root / "commands"
    commands.mkdir()
    validator = commands / "systemd-analyze"
    validator.write_text('#!/bin/sh\nexit 0\n')
    validator.chmod(0o755)
    ctl = commands / "systemctl"
    ctl.write_text('''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
p=Path(os.environ["SERVICE_STATE"])
s=json.loads(p.read_text()) if p.exists() else {"active":False,"enabled":False}
command=sys.argv[2]
if command=="is-active": sys.exit(0 if s["active"] else 1)
if command=="is-enabled":
 print("enabled" if s["enabled"] else "disabled"); sys.exit(0 if s["enabled"] else 1)
if command=="enable": s["enabled"]=True
if command=="disable": s["enabled"]=False
if command=="stop": s["active"]=False
if command=="restart":
 marker=Path(os.environ.get("FAIL_ONCE", "/nonexistent/unused"))
 if os.environ.get("FAIL_ONCE") and not marker.exists():
  marker.touch(); sys.exit(1)
 s["active"]=True
p.write_text(json.dumps(s))
''')
    ctl.chmod(0o755)
    env = dict(os.environ, HOME=str(home), XDG_CONFIG_HOME=str(home / ".config"),
               XDG_DATA_HOME=str(home / ".local/share"), PATH=f"{commands}:{os.environ['PATH']}", SERVICE_STATE=str(root / "service.json"))
    args = [str(script), "--source-dir", str(source)]
    subprocess.run(args, env=env, check=True, capture_output=True)
    installed = home / ".local/share/lumina/sunshine-cpu/state"
    unit = home / ".config/systemd/user/lumina-sunshine-cpu.service"
    previous = unit.read_bytes()
    assert b"$$literal %%specifier" in previous
    assert b"Restart=on-failure" in previous and b"StartLimitBurst=3" in previous
    assert b"/.cache/" not in previous
    assert str(state) not in (installed / "sunshine.conf").read_text()
    assert (installed / "sunshine_state.json").read_text() == '{"paired":"retained"}'
    assert installed.stat().st_mode & 0o777 == 0o700
    assert (installed / "sunshine_state.json").stat().st_mode & 0o777 == 0o600
    (state / "sunshine_state.json").write_text("cache-changed")
    subprocess.run(args, env=env, check=True, capture_output=True)
    assert (installed / "sunshine_state.json").read_text() == '{"paired":"retained"}'
    failed = subprocess.run(args, env=dict(env, FAIL_ONCE=str(root / "fail-once")), capture_output=True)
    assert failed.returncode == 1
    assert unit.read_bytes() == previous
    assert json.loads((root / "service.json").read_text()) == {"active": True, "enabled": True}
    (source / "build-shm/sunshine").write_text("ordinary Sunshine without patched capture")
    assert subprocess.run(args, env=env, capture_output=True).returncode == 1
    assert unit.read_bytes() == previous
print("CPU installer checks passed: persistent paths, private retained state, literal paths, startup rollback, stock-build rejection")
