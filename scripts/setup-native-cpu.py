#!/usr/bin/env python3
"""Install the native CPU host as a separate, reversible user service."""
import argparse
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
from native_cpu_pairing import FirstInvitation, PairingError

SERVICE = "lumina-native-cpu.service"
PROC_ROOT = Path("/proc")
PRIVATE_LAN_NETWORKS = tuple(map(ipaddress.ip_network, (
    "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7",
)))


class InstallationError(ValueError):
    """A safe, actionable installer diagnostic containing no child output."""


def expected_release_version(source):
    """Use the checkout contract or a complete, hash-checked standalone bundle."""
    directory = Path(__file__).resolve().parent
    metadata_path = directory / "release-metadata.json"
    manifest_path = directory / "native-cpu-manifest.json"
    if not metadata_path.exists() and not manifest_path.exists():
        return subprocess.run([str(directory / "release-metadata.sh"), "--version-only"],
                              check=True, capture_output=True, timeout=15).stdout.decode().strip()
    try:
        if metadata_path.stat().st_size > 65536 or manifest_path.stat().st_size > 4096:
            raise ValueError("Oversized bundle contract")
        metadata = json.loads(metadata_path.read_text())
        manifest = json.loads(manifest_path.read_text())
        version = metadata["version"]
        if metadata["schema"] != "lumina.release-metadata/v1" or not isinstance(version, str) or not re.fullmatch(r"\d+\.\d+\.\d+", version):
            raise ValueError("Invalid release contract")
        artifacts = manifest["artifacts"]
        if manifest["schema"] != "lumina.native-cpu-bundle/v1" or manifest["version"] != version or not isinstance(artifacts, dict) or set(artifacts) != {"lumina-host-agent", "lumina-cpu-launch"}:
            raise ValueError("Invalid payload contract")
        for name, digest in artifacts.items():
            if not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest):
                raise ValueError("Invalid payload digest")
            if hashlib.sha256((source / name).read_bytes()).hexdigest() != digest:
                raise ValueError("Payload mismatch")
    except (OSError, ValueError, TypeError, KeyError) as error:
        raise InstallationError("Native CPU bundle is incomplete or changed; obtain the complete matching bundle") from error
    return version


def lan_firewall_command(bind, client):
    """One explicitly authorized LAN client, one UDP listener; never a subnet scan."""
    try:
        source = ipaddress.ip_address(client)
        address, raw_port = bind.rsplit(":", 1)
        listener = ipaddress.ip_address(address.strip("[]"))
        port = int(raw_port)
    except ValueError as error:
        raise InstallationError("Use a numeric LAN client address and a valid listening address") from error
    if not any(source.version == network.version and source in network for network in PRIVATE_LAN_NETWORKS):
        raise InstallationError("LAN access requires one private local-network client address")
    if source.version != listener.version or not 1 <= port <= 65535:
        raise InstallationError("The LAN client and listener must use the same address family and a valid port")
    target = "any" if listener.is_unspecified else str(listener)
    return ["ufw", "allow", "in", "proto", "udp", "from", str(source),
            "to", target, "port", str(port), "comment", "lumina-native-lan"]


def configure_lan_firewall(bind, client, dry_run=False):
    command = lan_firewall_command(bind, client)
    if dry_run:
        print(json.dumps({"action": "allow_lan_client", "command": command}))
        return
    if os.geteuid() != 0:
        raise InstallationError("LAN firewall setup needs administrator access; run this firewall-only command with sudo")
    executable = shutil.which("ufw")
    if executable is None:
        raise InstallationError("UFW is unavailable; configure the computer's firewall to permit this LAN client")
    command[0] = executable
    result = subprocess.run(command, capture_output=True, timeout=15)
    if result.returncode != 0:
        raise InstallationError("The firewall could not enable local access; its existing rules were retained")
    print("Local access configured for this client. Firewall activation and existing rules were retained.")


def quote(value):
    value = str(value)
    if any(ord(c) < 32 or ord(c) == 127 for c in value):
        raise InstallationError("Control characters are not allowed in service arguments")
    return '"' + value.replace("\\", "\\\\").replace('"', '\\"').replace("%", "%%").replace("$", "$$") + '"'


def ctl(*args, check=True):
    return subprocess.run(["systemctl", "--user", *args], check=check,
                          capture_output=True, timeout=15)


def require_running_binary(binary, pid):
    if pid <= 0:
        raise InstallationError("Native host has no running process")
    expected = hashlib.sha256(binary.read_bytes()).hexdigest()
    try:
        actual = hashlib.sha256((PROC_ROOT / str(pid) / "exe").read_bytes()).hexdigest()
    except OSError as error:
        raise InstallationError("Cannot verify the running native host executable") from error
    if actual != expected:
        raise InstallationError("Running native host differs from the selected build; install it before testing")
    return expected


def verify_runtime(source):
    expected_release_version(source)
    ctl("is-active", "--quiet", SERVICE)
    pid = int(ctl("show", SERVICE, "--property=MainPID", "--value").stdout)
    return {"service": SERVICE, "pid": pid,
            "binary_sha256": require_running_binary(source / "lumina-host-agent", pid)}


def paths():
    root = Path(os.environ.get("XDG_DATA_HOME", Path.home() / ".local/share")) / "lumina/native-cpu"
    unit = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "systemd/user" / SERVICE
    return root.absolute(), unit.absolute()


def atomic_write(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as file:
        temporary = Path(file.name)
        try:
            file.write(data)
            file.flush()
            os.fsync(file.fileno())
            file.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def make_unit(release, state, bind, audio, credential=False, allow_app_launch=False, cursor_mode="embedded", nearby=False):
    args = [release / "lumina-cpu-launch", release / "lumina-host-agent",
            "--cursor-mode", cursor_mode, "--bind", bind, "--codec", "h264",
            "--encoder", "cpu", "--fps", "60",
            "--max-width", "1920", "--max-height", "1080", "--bitrate-kbps", "12000",
            "--identity-dir", state / "identity", "--trust-store", state / "trust.json",
            "--cert-out", state / "cert.der", "--sharing-state", state / "sharing.json",
            "--on-disconnect", "none", "--host-name", "Lumina Native"]
    if not nearby:
        args += ["--no-nearby"]
    if audio:
        args += ["--audio"]
    if allow_app_launch:
        args += ["--allow-app-launch"]
    if credential:
        args += ["--device-password-file", state / "credential"]
    return f'''[Unit]
Description=Lumina native CPU screen sharing
After=graphical-session.target
PartOf=graphical-session.target
StartLimitIntervalSec=120
StartLimitBurst=3

[Service]
Type=simple
ExecStart={" ".join(map(quote, args))}
Restart=on-failure
RestartSec=10s
TimeoutStopSec=5s
UMask=0077

[Install]
WantedBy=graphical-session.target
'''


def install(source, bind, audio=False, dry_run=False, credential_file=None, allow_app_launch=False, cursor_mode="embedded", nearby=False,
            pairing_address=None, pairing_output=None, viewer_name=None):
    if cursor_mode not in ("embedded", "local"):
        raise InstallationError("Cursor mode must be embedded or local")
    address, port = bind.rsplit(":", 1)
    ipaddress.ip_address(address.strip("[]"))
    if not 1 <= int(port) <= 65535:
        raise InstallationError("Invalid port")
    if audio and not all(Path(p).is_file() for p in ("/usr/bin/pactl", "/usr/bin/parec")):
        raise InstallationError("System audio requires pactl and parec")
    binary, launcher = source / "lumina-host-agent", source / "lumina-cpu-launch"
    for file in (binary, launcher):
        if not file.is_file() or not os.access(file, os.X_OK):
            raise InstallationError("Missing executable native CPU host or mandatory launcher")
    expected = expected_release_version(source)
    version = subprocess.run([str(launcher), str(binary), "--version"], check=True,
                             capture_output=True, timeout=15).stdout.decode().strip()
    if version != f"lumina-host-agent {expected}":
        raise InstallationError("Host version does not match this release")
    # Prove this artifact can serve this installer's fixed CPU H.264 profile.
    # This uses synthetic pixels only and runs before any service/state mutation.
    try:
        probe = subprocess.run([str(launcher), str(binary), "--probe-cpu-encoder"],
                               check=True, capture_output=True, timeout=10)
        if b"lumina-cpu-encoder-ready/v1" not in probe.stdout.splitlines():
            raise InstallationError("CPU H.264 encoder check did not complete")
    except (subprocess.SubprocessError, OSError) as error:
        raise InstallationError("This host build cannot encode CPU H.264; keep the current service and install a CPU-enabled build") from error
    root, unit = paths()
    state = root / "state"
    if (pairing_output is not None or viewer_name is not None) and pairing_address is None:
        raise InstallationError("Invitation output and device name require --pairing-address")
    if pairing_address is not None and credential_file is not None:
        raise InstallationError("First-device pairing creates its own credential; do not combine it with --credential-file")
    invitation = None
    if pairing_address is not None:
        try:
            invitation = FirstInvitation(state, unit, pairing_address, int(port), pairing_output, viewer_name, allow_app_launch)
        except PairingError as error:
            raise InstallationError(str(error)) from error
    credential = None
    if credential_file:
        if credential_file.stat().st_mode & 0o077:
            raise InstallationError("Credential file must be private (0600 or stricter)")
        credential = credential_file.read_bytes()
        if not 1 <= len(credential.strip()) <= 512:
            raise InstallationError("Credential file is empty or too large")
        if (state / "credential").exists() and (state / "credential").read_bytes() != credential:
            raise InstallationError("Existing credential differs; use explicit device rotation")
    use_credential = credential is not None or (state / "credential").exists()
    if not ipaddress.ip_address(address.strip("[]")).is_loopback and not use_credential and not (state / "trust.json").exists() and invitation is None:
        raise InstallationError("Use --pairing-address for fresh setup, or provide --credential-file / retained viewer trust")
    digest = hashlib.sha256(binary.read_bytes() + launcher.read_bytes()).hexdigest()
    release = root / "releases" / digest
    content = make_unit(release, state, bind, audio, use_credential, allow_app_launch, cursor_mode, nearby).encode()
    if dry_run:
        preview = {"service": SERVICE, "release": str(release), "state": str(state),
                   "bind": bind, "audio": audio, "nearby": nearby, "app_launch": allow_app_launch, "cursor_mode": cursor_mode, "version": expected}
        if invitation is not None:
            preview.update(pairing_address=invitation.address, pairing_output=str(invitation.output), pairing_permissions=invitation.permissions)
        print(json.dumps(preview))
        return
    root.mkdir(parents=True, exist_ok=True)
    root.chmod(0o700)
    (root / "releases").mkdir(exist_ok=True)
    if not release.exists():
        with tempfile.TemporaryDirectory(prefix="release-", dir=root) as directory:
            staged = Path(directory) / "payload"
            staged.mkdir()
            for file in (binary, launcher):
                shutil.copy2(file, staged / file.name)
                (staged / file.name).chmod(0o755)
            staged.rename(release)
    for supplied in (binary, launcher):
        if (release / supplied.name).read_bytes() != supplied.read_bytes():
            raise InstallationError("Installed native CPU payload differs from the selected build")
    # Validate the actual installed launcher, not just the supplied source.
    subprocess.run([str(release / launcher.name), str(release / binary.name), "--version"],
                   check=True, capture_output=True, timeout=15)
    if invitation is None:
        state.mkdir(exist_ok=True, mode=0o700)
        state.chmod(0o700)
        if credential is not None and not (state / "credential").exists():
            atomic_write(state / "credential", credential)
    unit.parent.mkdir(parents=True, exist_ok=True)
    previous = unit.read_bytes() if unit.exists() else None
    was_active = ctl("is-active", "--quiet", SERVICE, check=False).returncode == 0
    was_enabled = ctl("is-enabled", SERVICE, check=False).stdout.strip() in (b"enabled", b"enabled-runtime")
    if invitation is not None and (was_active or was_enabled):
        raise InstallationError("An existing native sharing service was found; update its retained setup without pairing options")
    with tempfile.TemporaryDirectory(prefix="native-unit-", dir=unit.parent) as directory:
        candidate = Path(directory) / SERVICE
        candidate.write_bytes(content)
        subprocess.run(["systemd-analyze", "--user", "verify", str(candidate)], check=True,
                       capture_output=True, timeout=15)
    completed = False
    unit_replaced = False
    try:
        if invitation is not None:
            invitation.create(release)
        atomic_write(unit, content)
        unit_replaced = True
        ctl("daemon-reload")
        ctl("enable", SERVICE)
        ctl("restart", SERVICE)
        # A process being briefly active is insufficient. Require its current
        # PID to publish a listening/control state and survive several polls.
        for _ in range(30):
            ctl("is-active", "--quiet", SERVICE)
            pid = int(ctl("show", SERVICE, "--property=MainPID", "--value").stdout)
            try:
                report = json.loads((state / "sharing.json").read_text())
                ready = report.get("pid") == pid and report.get("controlReady") is True
                ready &= report.get("videoState") != "failed" and report.get("port") == int(port)
            except (OSError, ValueError):
                ready = False
            if ready:
                break
            time.sleep(0.1)
        else:
            raise InstallationError("Native host did not publish a healthy listening state")
        time.sleep(1)
        ctl("is-active", "--quiet", SERVICE)
        current_pid = int(ctl("show", SERVICE, "--property=MainPID", "--value").stdout)
        final_report = json.loads((state / "sharing.json").read_text())
        if current_pid != pid or final_report.get("pid") != pid or final_report.get("videoState") == "failed":
            raise InstallationError("Native host failed during startup validation")
        binary_digest = require_running_binary(binary, current_pid)
        if invitation is not None:
            invitation.publish()
            invitation.finish()
        atomic_write(root / "install-metadata.json", json.dumps({
            "schema": "lumina.native-cpu/v1", "version": expected, "release_sha256": digest,
            "binary_sha256": binary_digest, "verified_pid": current_pid,
            "service": SERVICE, "bind": bind, "audio": audio, "nearby": nearby, "cursor_mode": cursor_mode,
            "capture": "wlr-shm", "encoder": "openh264", "state_retained": invitation is None,
        }, indent=2).encode() + b"\n")
        completed = True
    except BaseException as error:
        if unit_replaced:
            ctl("stop", SERVICE, check=False)
            if previous is None:
                unit.unlink(missing_ok=True)
            else:
                atomic_write(unit, previous)
            ctl("daemon-reload")
            ctl("enable" if was_enabled else "disable", SERVICE)
            if was_active:
                ctl("restart", SERVICE)
        if isinstance(error, PairingError):
            raise InstallationError(str(error)) from error
        raise
    finally:
        if invitation is not None and not completed:
            invitation.rollback()
    if invitation is not None:
        print(invitation.describe())
    print(f"Installed {SERVICE}. {'Existing pairings retained. ' if invitation is None else ''}Screen acceptance requires an authenticated viewer.")


def uninstall(dry_run=False):
    root, unit = paths()
    if dry_run:
        print(f"Remove {SERVICE}; retain private identity and pairings at {root / 'state'}")
        return
    ctl("disable", "--now", SERVICE)
    unit.unlink(missing_ok=True)
    ctl("daemon-reload")
    shutil.rmtree(root / "releases", ignore_errors=True)
    (root / "install-metadata.json").unlink(missing_ok=True)
    print(f"Removed {SERVICE}; identity and pairings retained at {root / 'state'}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-dir", type=Path)
    parser.add_argument("--bind", default="0.0.0.0:4434")
    parser.add_argument("--audio", action="store_true")
    parser.add_argument("--nearby", action="store_true",
                        help="Advertise this retained host identity and interface addresses on the local network; viewer authentication remains required")
    parser.add_argument("--cursor-mode", choices=("embedded", "local"), default="embedded",
                        help="Use local for immediate desktop pointing; embedded also shows the host pointer to touch/watch-only viewers")
    parser.add_argument("--allow-app-launch", action="store_true",
                        help="Allow trusted devices with an app_launch grant to open installed apps")
    parser.add_argument("--credential-file", type=Path, help="Existing private credential for first installation; retained on updates")
    parser.add_argument("--pairing-address", metavar="HOST:PORT",
                        help="Fresh setup only: create a private device invitation granting screen view/control, clipboard and file transfer; use this computer's LAN/Tailscale address")
    parser.add_argument("--pairing-output", type=Path, help="New private invitation file; defaults to retained state/pairing.txt")
    parser.add_argument("--viewer-name", help="Name of the device receiving this first invitation")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--verify-running", action="store_true",
                        help="Read-only: require the current service process to match --source-dir")
    parser.add_argument("--uninstall", action="store_true")
    parser.add_argument("--configure-lan-from", metavar="CLIENT_IP",
                        help="Firewall-only: explicitly allow one private LAN client; use sudo, or --dry-run to preview")
    args = parser.parse_args()
    pairing_options = args.pairing_address is not None or args.pairing_output is not None or args.viewer_name is not None
    try:
        if args.configure_lan_from:
            if args.source_dir or args.verify_running or args.uninstall or args.audio or args.nearby or args.allow_app_launch or args.credential_file or args.cursor_mode != "embedded" or pairing_options:
                parser.error("--configure-lan-from is firewall-only and cannot be combined with service installation options")
            configure_lan_firewall(args.bind, args.configure_lan_from, args.dry_run)
        elif args.verify_running:
            if not args.source_dir or args.uninstall or args.dry_run or args.audio or args.nearby or args.allow_app_launch or args.credential_file or args.cursor_mode != "embedded" or pairing_options:
                parser.error("--verify-running requires --source-dir and cannot be combined with installation options")
            print(json.dumps(verify_runtime(args.source_dir.expanduser().resolve())))
        elif args.uninstall:
            if args.source_dir or args.audio or args.nearby or args.allow_app_launch or args.credential_file or args.cursor_mode != "embedded" or pairing_options:
                parser.error("--uninstall cannot be combined with installation options")
            uninstall(args.dry_run)
        elif args.source_dir:
            if os.geteuid() == 0:
                raise InstallationError("Install the user service as your desktop account; sudo is only needed for firewall-only setup")
            install(args.source_dir.expanduser().resolve(), args.bind, args.audio, args.dry_run, args.credential_file, args.allow_app_launch, args.cursor_mode, args.nearby,
                    args.pairing_address, args.pairing_output, args.viewer_name)
        else:
            parser.error("--source-dir is required for installation")
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        # Never echo child output, which could include pairing credentials.
        reason = str(error) if isinstance(error, InstallationError) else type(error).__name__
        if args.configure_lan_from:
            parser.exit(1, f"LAN firewall setup failed: {reason}.\n")
        parser.exit(1, f"Native CPU installation failed: {reason}. For service failures, inspect journalctl --user -u {SERVICE}.\n")


if __name__ == "__main__":
    main()
