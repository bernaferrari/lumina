#!/usr/bin/env python3
"""Install Lumina's per-user updater and timer without changing sharing or trust."""
import argparse
import contextlib
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


@contextlib.contextmanager
def idle_install(home=None):
    """Hold update/session admission while preparing and replacing an installation."""
    import update
    updater = update.Updater(home=home)
    try:
        with updater.lock('update-action.lock'), updater.lock('update.lock'):
            updater.recover_pending_activation()
            for unit in (update.UNIT, 'lumina-host-agent.service', 'lumina-native-cpu.service'):
                if update.run(['systemctl', '--user', 'is-active', '--quiet', unit]).returncode == 0:
                    raise ValueError('Turn sharing off before reinstalling. The running host was kept.')
            if updater.binary.is_symlink():
                raise ValueError('Use your package manager to replace this installation.')
            yield updater
    except BlockingIOError as error:
        raise ValueError('End your Lumina sessions before reinstalling. Nothing was replaced.') from error


def atomic_write_text(path, content, mode=0o644):
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temporary = tempfile.mkstemp(prefix='.' + path.name + '.', dir=path.parent)
    try:
        with os.fdopen(fd, 'w', encoding='utf-8') as handle:
            handle.write(content)
            handle.flush()
            os.fsync(handle.fileno())
        os.chmod(temporary, mode)
        os.replace(temporary, path)
    except BaseException:
        with contextlib.suppress(OSError):
            os.unlink(temporary)
        raise


def install_binary(binary, home=None, source=None):
    with idle_install(home) as updater, updater.activation(manages_timer=source is not None):
        updater.binary.parent.mkdir(parents=True, exist_ok=True)
        updater.replace_binary(binary)
        if source is not None:
            activate(source, updater.home)


def activate(source, home=None, start_timer=True):
    source = Path(source).resolve()
    home = Path(home or Path.home())
    key = source / 'update-public.pem'
    if not key.is_file():
        key = source.parent / 'distribution/updates/update-public.pem'
    if not key.is_file():
        raise ValueError('The update public key is missing.')
    root = home / '.local/share/lumina-updater'
    root.mkdir(parents=True, exist_ok=True, mode=0o700)
    fingerprint = hashlib.sha256()
    for entry in sorted(source.rglob('*')):
        if entry.is_file() and '__pycache__' not in entry.parts:
            fingerprint.update(entry.relative_to(source).as_posix().encode())
            fingerprint.update(entry.read_bytes())
    fingerprint.update(key.read_bytes())
    release = root / 'releases' / fingerprint.hexdigest()
    if not release.exists():
        release.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=release.parent) as temporary:
            prepared = Path(temporary) / 'omarchy'
            shutil.copytree(source, prepared, ignore=shutil.ignore_patterns('__pycache__'))
            shutil.copy2(key, prepared / 'update-public.pem')
            os.replace(prepared, release)
    current = root / 'current'
    temporary = root / '.current-next'
    temporary.unlink(missing_ok=True)
    temporary.symlink_to(release)
    os.replace(temporary, current)
    bin_dir = home / '.local/bin'
    bin_dir.mkdir(parents=True, exist_ok=True)
    cli = bin_dir / 'lumina-update'
    atomic_write_text(
        cli,
        '#!/usr/bin/env bash\nset -euo pipefail\nexec python3 "$HOME/.local/share/lumina-updater/current/update.py" "$@"\n',
        mode=0o755,
    )
    manager = bin_dir / 'lumina-omarchy'
    manager_next = bin_dir / '.lumina-omarchy-next'
    manager_next.unlink(missing_ok=True)
    manager_next.symlink_to(current / 'bin/lumina-omarchy')
    os.replace(manager_next, manager)
    config = Path(os.environ.get('XDG_CONFIG_HOME') or home / '.config')
    if not config.is_absolute():
        config = home / '.config'
    plugins = config / 'omarchy/plugins'
    plugin = plugins / 'lumina'
    if plugins.is_dir():
        if plugin.is_dir() and not plugin.is_symlink():
            backup = root / 'previous-plugin'
            if backup.exists():
                shutil.rmtree(backup)
            os.replace(plugin, backup)
        next_plugin = plugins / '.lumina-next'
        next_plugin.unlink(missing_ok=True)
        next_plugin.symlink_to(current / 'plugin')
        os.replace(next_plugin, plugin)
        # Automatic updates keep the same manifest. Refresh the running QML
        # when possible, but a logged-out desktop will pick it up next launch.
        if not start_timer and home == Path.home() and shutil.which('omarchy-shell'):
            with contextlib.suppress(OSError, subprocess.TimeoutExpired):
                subprocess.run(['omarchy-shell', 'shell', 'reloadPlugins'], timeout=5, capture_output=True)
    if start_timer:
        units = config / 'systemd/user'
        units.mkdir(parents=True, exist_ok=True)
        executable = str(cli).replace('\\', '\\\\').replace('"', '\\"').replace('%', '%%').replace('$', '$$')
        if '\n' in executable or '\r' in executable:
            raise ValueError('Invalid installation path.')
        atomic_write_text(
            units / 'lumina-update.service',
            '[Unit]\nDescription=Check Lumina release updates\n\n[Service]\nType=oneshot\nExecStart="' + executable + '" tick\nTimeoutStartSec=5min\n',
        )
        atomic_write_text(
            units / 'lumina-update.timer',
            '[Unit]\nDescription=Keep Lumina updates available\n\n[Timer]\nOnBootSec=5min\nOnUnitActiveSec=2min\nRandomizedDelaySec=30s\n\n[Install]\nWantedBy=timers.target\n',
        )
        subprocess.run(['systemctl', '--user', 'daemon-reload'], check=True, capture_output=True)
        subprocess.run(['systemctl', '--user', 'enable', '--now', 'lumina-update.timer'], check=True, capture_output=True)
    return release


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path)
    parser.add_argument('--install-binary', type=Path, help='Replace a developer-built host only while sharing is off')
    args = parser.parse_args()
    if args.install_binary:
        install_binary(args.install_binary, source=args.source)
    else:
        with idle_install() as installation, installation.activation():
            activate(args.source or Path(__file__).parent)
