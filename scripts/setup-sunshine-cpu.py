#!/usr/bin/env python3
"""Install the validated Sunshine SHM capture and GPU isolation launcher.

The ordinary Sunshine build is not a substitute: software encoding can still
capture via AMD DMA-BUF/EGL. Supply the proven patched checkout explicitly.
This installer retains its pairings, installs outside cache, and restores the
previous unit and activation state if startup fails.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

SERVICE = "lumina-sunshine-cpu.service"


def unit_quote(path):
    value = str(path)
    if "\n" in value or "\r" in value:
        raise ValueError("Paths cannot contain newlines")
    return '"' + value.replace("\\", "\\\\").replace('"', '\\"').replace("%", "%%").replace("$", "$$") + '"'


def systemctl(*args, check=True):
    return subprocess.run(["systemctl", "--user", *args], check=check, capture_output=True)


def private_tree(root):
    root.chmod(0o700)
    for item in root.rglob("*"):
        if not item.is_symlink():
            item.chmod(0o700 if item.is_dir() else 0o600)


def relocate_config(config, incoming_state, state):
    path_keys = {"pkey", "cert", "file_state", "credentials_file", "file_apps", "log_path"}
    lines = []
    for line in config.splitlines():
        if "=" in line and line.split("=", 1)[0].strip() in path_keys:
            key, value = line.split("=", 1)
            path = Path(value.strip()).expanduser()
            if not path.is_absolute():
                path = incoming_state / path
            relative = path.resolve().relative_to(incoming_state.resolve())
            line = f"{key.strip()} = {state / relative}"
        lines.append(line)
    return "\n".join(lines) + "\n"


def install(source, dry_run):
    binary = source / "build-shm/sunshine"
    launcher = source / "no-gpu-launch"
    incoming_state = source / "run-shm"
    if not binary.is_file() or b"SUNSHINE_WLR_SHM" not in binary.read_bytes():
        raise ValueError("Supply the proven Sunshine build with CPU shared-memory capture")
    if not launcher.is_file() or not incoming_state.is_dir():
        raise ValueError("Missing GPU isolation launcher or existing Sunshine state")
    config = (incoming_state / "sunshine.conf").read_text()
    settings = dict(line.split("=", 1) for line in config.splitlines() if "=" in line and not line.lstrip().startswith("#"))
    settings = {k.strip(): v.strip() for k, v in settings.items()}
    if settings.get("encoder") != "software" or settings.get("capture") != "wlr":
        raise ValueError("The supplied configuration must use the validated software/wlr capture path")
    root = Path(os.environ.get("XDG_DATA_HOME", Path.home() / ".local/share")) / "lumina/sunshine-cpu"
    state = root / "state"
    digest = hashlib.sha256(binary.read_bytes() + launcher.read_bytes()).hexdigest()[:20]
    release = root / "releases" / digest
    unit_dir = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "systemd/user"
    unit = unit_dir / SERVICE
    if dry_run:
        print(json.dumps({"service": SERVICE, "release": str(release), "state": str(state), "gpu_access": "blocked by launcher"}))
        return
    root.mkdir(parents=True, exist_ok=True)
    root.chmod(0o700)
    release.mkdir(parents=True, exist_ok=True)
    for src, name in ((binary, "sunshine"), (launcher, "no-gpu-launch")):
        shutil.copy2(src, release / name)
        (release / name).chmod(0o755)
    # This verifies Landlock and refuses unsupported isolation before touching
    # the active service. --version does not start capture.
    subprocess.run([str(release / "no-gpu-launch"), str(release / "sunshine"), "--version"],
                   env=dict(os.environ, SUNSHINE_WLR_SHM="1", LIBGL_ALWAYS_SOFTWARE="1"),
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=15)
    previous_unit = unit.read_bytes() if unit.exists() else None
    was_active = systemctl("is-active", "--quiet", SERVICE, check=False).returncode == 0
    enabled = systemctl("is-enabled", SERVICE, check=False)
    was_enabled = enabled.stdout.strip() in (b"enabled", b"enabled-runtime")
    unit_dir.mkdir(parents=True, exist_ok=True)
    changed = False
    try:
        if was_active:
            systemctl("stop", SERVICE)
        if not state.exists():
            with tempfile.TemporaryDirectory(prefix="sunshine-state-", dir=root) as staging:
                copied = Path(staging) / "state"
                shutil.copytree(incoming_state, copied, symlinks=False)
                new_config = relocate_config(config, incoming_state, state)
                (copied / "sunshine.conf").write_text(new_config)
                private_tree(copied)
                copied.rename(state)
        content = f'''[Unit]
Description=Lumina Sunshine CPU shared-memory capture
After=graphical-session.target
PartOf=graphical-session.target
StartLimitIntervalSec=120
StartLimitBurst=3

[Service]
Type=simple
Environment=SUNSHINE_WLR_SHM=1
Environment=LIBGL_ALWAYS_SOFTWARE=1
ExecStart={unit_quote(release / "no-gpu-launch")} {unit_quote(release / "sunshine")} {unit_quote(state / "sunshine.conf")}
WorkingDirectory={str(state).replace("%", "%%")}
Restart=on-failure
RestartSec=10s
TimeoutStopSec=5
UMask=0077

[Install]
WantedBy=graphical-session.target
'''
        temp_unit = unit.with_suffix(".service.new")
        temp_unit.write_text(content)
        # Validate directives before replacing the running service. Path
        # directives preserve interior whitespace and do not use ExecStart's
        # shell-like quoting rules.
        with tempfile.TemporaryDirectory(prefix="sunshine-unit-", dir=unit_dir) as validation:
            candidate = Path(validation) / SERVICE
            candidate.write_text(content)
            subprocess.run(["systemd-analyze", "--user", "verify", str(candidate)], check=True,
                           stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
        temp_unit.replace(unit)
        changed = True
        systemctl("daemon-reload")
        systemctl("enable", SERVICE)
        systemctl("restart", SERVICE)
        systemctl("is-active", "--quiet", SERVICE)
        (root / "install-metadata.json").write_text(json.dumps({"schema": "lumina.sunshine-cpu/v1", "binary_sha256": hashlib.sha256(binary.read_bytes()).hexdigest(), "launcher_sha256": hashlib.sha256(launcher.read_bytes()).hexdigest(), "capture": "wlr-shm", "encoder": "software", "state_retained": True}, indent=2) + "\n")
    except Exception:
        if changed:
            systemctl("stop", SERVICE, check=False)
            if previous_unit is None:
                systemctl("disable", SERVICE, check=False)
                unit.unlink(missing_ok=True)
            else:
                unit.write_bytes(previous_unit)
            systemctl("daemon-reload", check=False)
            if previous_unit is not None:
                systemctl("enable" if was_enabled else "disable", SERVICE, check=False)
        if was_active:
            systemctl("restart", SERVICE)
        raise
    print(f"Installed {SERVICE}: persistent CPU capture, retained pairings, GPU isolation, bounded restart")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-dir", required=True, type=Path)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    try:
        install(args.source_dir.expanduser().resolve(), args.dry_run)
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        # Do not echo subprocess output: Sunshine logs can include pairing data.
        action = ""
        if isinstance(error, subprocess.CalledProcessError):
            action = f" ({Path(error.cmd[0]).name})"
        parser.exit(1, f"CPU Sunshine installation failed: {type(error).__name__}{action}. Previous service restoration was attempted.\n")


if __name__ == "__main__":
    main()
