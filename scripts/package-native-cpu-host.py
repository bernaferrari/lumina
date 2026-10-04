#!/usr/bin/env python3
"""Package the Linux CPU host without requiring a checkout on the destination."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile


def package(source, metadata_path, output, architecture):
    metadata = json.loads(metadata_path.read_text())
    version = metadata.get("version") if isinstance(metadata, dict) else None
    if not isinstance(metadata, dict) or metadata.get("schema") != "lumina.release-metadata/v1" or not isinstance(version, str) or not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise ValueError("Invalid release metadata")
    if architecture not in ("x86_64", "aarch64", "arm64"):
        raise ValueError("Unsupported native CPU package architecture")
    names = ("lumina-host-agent", "lumina-cpu-launch")
    for name in names:
        if not (source / name).is_file() or not os.access(source / name, os.X_OK):
            raise ValueError("Missing native CPU host or mandatory launcher")
    # Both probes run through the same mandatory isolation launcher. They do not
    # capture a display, start a service, or touch a user's enrollment state.
    reported = subprocess.run([str(source / names[1]), str(source / names[0]), "--version"],
                              capture_output=True, check=True, timeout=15).stdout.decode().strip()
    if reported != f"lumina-host-agent {version}":
        raise ValueError("Native CPU host version does not match release metadata")
    probe = subprocess.run([str(source / names[1]), str(source / names[0]), "--probe-cpu-encoder"],
                           capture_output=True, check=True, timeout=10)
    if b"lumina-cpu-encoder-ready/v1" not in probe.stdout.splitlines():
        raise ValueError("Native CPU H.264 encoder check did not complete")
    manifest = {"schema": "lumina.native-cpu-bundle/v1", "version": version,
                "architecture": architecture,
                "artifacts": {name: hashlib.sha256((source / name).read_bytes()).hexdigest() for name in names}}
    output.mkdir(parents=True, exist_ok=True)
    archive = output / f"lumina-native-cpu-linux-{architecture}-{version}.tar.gz"
    with tempfile.TemporaryDirectory(prefix="native-cpu-package-", dir=output) as temporary:
        bundle = Path(temporary) / "lumina-native-cpu"
        (bundle / "bin").mkdir(parents=True)
        for name in names:
            shutil.copy2(source / name, bundle / "bin" / name)
            (bundle / "bin" / name).chmod(0o755)
            if hashlib.sha256((bundle / "bin" / name).read_bytes()).hexdigest() != manifest["artifacts"][name]:
                raise ValueError("Native CPU payload changed during packaging")
        for name in ("setup-native-cpu.py", "native_cpu_pairing.py"):
            shutil.copy2(Path(__file__).with_name(name), bundle / name)
        shutil.copy2(metadata_path, bundle / "release-metadata.json")
        (bundle / "native-cpu-manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")
        (bundle / "install.sh").write_text('''#!/usr/bin/env sh
set -eu
LUMINA_BUNDLE_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
exec python3 "$LUMINA_BUNDLE_DIR/setup-native-cpu.py" --source-dir "$LUMINA_BUNDLE_DIR/bin" "$@"
''')
        (bundle / "install.sh").chmod(0o755)
        (bundle / "README.txt").write_text('''Lumina Linux native CPU host
===========================

This bundle contains the matching host, mandatory CPU isolation launcher,
installer and version/hash contracts. No Rust toolchain or project checkout
is required on the receiving computer. It is an unsigned engineering beta.

Requirements: Linux with Landlock ABI 5+, a logged-in Hyprland/Omarchy desktop,
Python 3 and systemd user services. Optional audio needs pactl and parec.

First install (replace omarchy with this computer's LAN/Tailscale address):
  ./install.sh --pairing-address omarchy:4434 --viewer-name 'My Mac' --nearby --cursor-mode local --dry-run
  ./install.sh --pairing-address omarchy:4434 --viewer-name 'My Mac' --nearby --cursor-mode local
Add --audio for system audio. Do not use sudo for service installation.
The first invitation grants screen viewing/control, clipboard and file
transfer. --allow-app-launch explicitly adds opening installed applications;
system/theme/power controls are not granted by this installer.

The installer prints only a private invitation path and certificate fingerprint.
Transfer that file privately to your viewer, paste its invitation into
Lumina's Add computer, and review the identity/permissions before confirming.
The independently revocable device credential is never printed. First pairing
options refuse existing identity or trust; they cannot reset retained setup.

Update a retained installation:
  ./install.sh --nearby --cursor-mode local
Include the same optional audio/app-launch settings you want to retain.
The current identity and pairings are retained; failed startup rolls back.
Every service requires independent device pairing. Old shared-password files
are retained for inspection, but cannot connect. An empty or legacy-only setup
needs a new invitation; updating does not regenerate its identity or grant access.

Create an invitation with the retained identity (choose a new device ID/file,
and replace omarchy with this computer's LAN/Tailscale address):
  umask 077
  LUMINA_STATE="${XDG_DATA_HOME:-$HOME/.local/share}/lumina/native-cpu/state"
  mkdir -p "$LUMINA_STATE/invitations"
  ./bin/lumina-cpu-launch ./bin/lumina-host-agent --require-pairing \\
    --identity-dir "$LUMINA_STATE/identity" --trust-store "$LUMINA_STATE/trust.json" \\
    --pairing-device-id my-mac --pairing-device-name 'My Mac' \\
    --advertise-address omarchy:4434 --export-pairing "$LUMINA_STATE/invitations/my-mac.txt" \\
    --no-nearby --on-disconnect none
Transfer that private file and review its identity/permissions in Lumina.
Add --allow-app-launch only if you also enabled it on the running service.

Read-only check of the running binary:
  ./install.sh --verify-running
Preview one scoped UFW rule (replace both numeric addresses):
  python3 ./setup-native-cpu.py --configure-lan-from 192.168.1.10 --bind 192.168.1.20:4434 --dry-run
Use sudo only for that firewall-only command when applying the rule.

Remove the service and binaries, retaining private identity and pairings:
  python3 ./setup-native-cpu.py --uninstall

Port/profile: UDP 4434, CPU H.264, 1080p60, 12 Mbps. The viewer must verify
the host certificate and authenticate. Additional-device invitations and
revocation use the native host management commands. No firewall access is
opened automatically. The hashes detect mixed or changed payloads; they are
not proof of signing or publisher authenticity.
''')
        temporary_archive = Path(temporary) / archive.name
        with tarfile.open(temporary_archive, "w:gz") as target:
            target.add(bundle, arcname=bundle.name)
        temporary_archive.replace(archive)
    return archive


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-dir", type=Path, required=True)
    parser.add_argument("--release-metadata", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--architecture", required=True)
    args = parser.parse_args()
    try:
        print(package(args.source_dir.resolve(), args.release_metadata.resolve(), args.output_dir.resolve(), args.architecture))
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        # Child output can contain enrollment secrets; diagnostics contain none.
        reason = str(error) if isinstance(error, ValueError) else type(error).__name__
        parser.exit(1, f"Native CPU package failed: {reason}.\n")


if __name__ == "__main__":
    main()
