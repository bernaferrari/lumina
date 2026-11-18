#!/usr/bin/env python3
"""Install an authenticated release without rebuilding or changing paired identities."""
import argparse
import importlib.util
import json
from pathlib import Path
import platform
import shutil
import subprocess

import update


def install(bundle):
    bundle = Path(bundle).resolve()
    metadata = json.loads((bundle / 'release.json').read_text())
    update.version(metadata.get('version'))
    architecture = {'arm64': 'aarch64'}.get(platform.machine(), platform.machine())
    if platform.system() != 'Linux' or metadata.get('architecture') != architecture:
        raise ValueError('This package is for a different computer.')
    if not shutil.which('pacman') or not (shutil.which('omarchy') or shutil.which('hyprctl')):
        raise ValueError('This installer requires Arch Linux with Omarchy or Hyprland.')
    binary = bundle / 'bin/lumina-host-agent'
    spec = importlib.util.spec_from_file_location('install_updater', Path(__file__).with_name('install-updater.py'))
    updater = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(updater)
    # This gate holds the same locks and checks as regular updates. Active hosts
    # are preserved, and no sharing, trust, or input permissions are reset.
    with updater.idle_install() as installation:
        # Never `pacman -Sy`: refreshing the database without upgrading is a partial upgrade.
        packages = subprocess.run(['sudo', 'pacman', '-S', '--needed', '--noconfirm',
                                   'wayland', 'libxcb', 'libxrandr', 'dbus', 'pipewire', 'libvpx',
                                   'opus', 'dav1d', 'openssl', 'mesa', 'libglvnd', 'alsa-lib',
                                   'libva', 'qrencode', 'wl-clipboard', 'python'])
        if packages.returncode:
            raise ValueError('System packages were not installed. If pacman could not find or '
                             'download a package, your package database is out of date: run '
                             '"sudo pacman -Syu", then run the installer again.')
        result = update.run([binary, '--version'])
        if result.returncode or result.stdout.strip() != 'lumina-host-agent ' + metadata['version']:
            raise ValueError('The release host does not match its version.')
        with installation.activation():
            installation.binary.parent.mkdir(parents=True, exist_ok=True)
            installation.replace_binary(binary)
            updater.activate(bundle / 'omarchy')
    has_omarchy = shutil.which('omarchy') is not None
    if has_omarchy:
        manager = Path.home() / '.local/bin/lumina-omarchy'
        if subprocess.run([manager, 'install']).returncode:
            raise SystemExit('The sharing host is installed. Run lumina-omarchy install to finish Omarchy integration.')
    readiness = subprocess.run(['python3', Path(__file__).with_name('check-readiness.py'),
                                Path.home() / '.local/bin/lumina-host-agent'])
    if readiness.returncode:
        print('Lumina is installed; finish the setup above before using remote control.')
        raise SystemExit(readiness.returncode)
    print('Installed. Open Lumina in the bar to share and pair your device.' if has_omarchy
          else 'Installed. Start sharing with: lumina-host-agent share start')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bundle', type=Path, required=True)
    try:
        install(parser.parse_args().bundle)
    except (OSError, ValueError, update.UpdateError, subprocess.SubprocessError) as error:
        raise SystemExit(f'Lumina could not be installed: {error}')
