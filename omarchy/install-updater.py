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
            for unit in (update.UNIT, 'lumina-host-agent.service', 'lumina-native-cpu.service'):
                if update.run(['systemctl', '--user', 'is-active', '--quiet', unit]).returncode == 0:
                    raise ValueError('Turn sharing off before reinstalling. The running host was kept.')
            recover_activation(updater)
            if updater.binary.is_symlink():
                raise ValueError('Use your package manager to replace this installation.')
            yield updater
    except BlockingIOError as error:
        raise ValueError('End your Lumina sessions before reinstalling. Nothing was replaced.') from error


def copy_path(source, destination):
    if source.is_symlink():
        destination.symlink_to(os.readlink(source))
    elif source.is_dir():
        shutil.copytree(source, destination, symlinks=True)
    elif source.exists():
        shutil.copy2(source, destination)


def sync_path(path):
    import update
    if path.is_symlink():
        return
    if path.is_dir():
        for entry in path.iterdir():
            sync_path(entry)
        update.flush_directory(path)
    elif path.is_file():
        with path.open('rb') as saved:
            os.fsync(saved.fileno())


def finish_activation(transaction_dir):
    import update
    (transaction_dir / 'journal.json').unlink()
    update.flush_directory(transaction_dir)
    shutil.rmtree(transaction_dir)
    update.flush_directory(transaction_dir.parent)


def recover_activation(installation):
    import update
    transaction_dir = installation.cache / 'install-activation'
    transaction = update.read_json(transaction_dir / 'journal.json', None)
    if transaction is None:
        # A crash before publishing the journal cannot have changed the install.
        if transaction_dir.exists():
            shutil.rmtree(transaction_dir)
        return
    timer = ['systemctl', '--user']
    unit = 'lumina-update.timer'
    if not transaction['active']:
        update.run([*timer, 'stop', unit])
    if not transaction['enabled']:
        update.run([*timer, 'disable', unit])
    for index, name in reversed(list(enumerate(transaction['targets']))):
        target = Path(name)
        backup = transaction_dir / str(index)
        if target.is_dir() and not target.is_symlink():
            shutil.rmtree(target)
        else:
            target.unlink(missing_ok=True)
        copy_path(backup, target)
        sync_path(target)
        if target.parent.is_dir():
            update.flush_directory(target.parent)
    commands = [['daemon-reload']]
    if transaction['enabled']:
        commands.append(['enable', unit])
    if transaction['active']:
        commands.append(['start', unit])
    for args in commands:
        result = update.run([*timer, *args])
        if result.returncode:
            raise ValueError('Installation recovery could not restore the updater timer. Run the installer again.')
    finish_activation(transaction_dir)


@contextlib.contextmanager
def restore_on_activation_failure(installation):
    """Persist the previous install before changing any managed file."""
    import update
    home = installation.home
    config = Path(os.environ.get('XDG_CONFIG_HOME') or home / '.config')
    if not config.is_absolute():
        config = home / '.config'
    root = home / '.local/share/lumina-updater'
    bin_dir = home / '.local/bin'
    units = config / 'systemd/user'
    managed = (
        installation.binary, root / 'current', root / 'previous-plugin',
        bin_dir / 'lumina-update', bin_dir / 'lumina-omarchy', config / 'omarchy/plugins/lumina',
        units / 'lumina-update.service', units / 'lumina-update.timer',
    )
    timer = ['systemctl', '--user']
    enabled = update.run([*timer, 'is-enabled', '--quiet', 'lumina-update.timer']).returncode == 0
    active = update.run([*timer, 'is-active', '--quiet', 'lumina-update.timer']).returncode == 0

    transaction_dir = installation.cache / 'install-activation'
    transaction_dir.mkdir(mode=0o700, parents=True)
    for index, source in enumerate(managed):
        copy_path(source, transaction_dir / str(index))
    sync_path(transaction_dir)
    update.atomic_json(transaction_dir / 'journal.json', {
        'targets': [str(path) for path in managed], 'enabled': enabled, 'active': active,
    })
    update.flush_directory(transaction_dir.parent)
    try:
        yield
        for target in managed:
            sync_path(target)
            if target.parent.is_dir():
                update.flush_directory(target.parent)
    except BaseException:
        recover_activation(installation)
        raise
    else:
        finish_activation(transaction_dir)


def install_binary(binary, home=None):
    with idle_install(home) as updater:
        updater.binary.parent.mkdir(parents=True, exist_ok=True)
        updater.replace_binary(binary)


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
    cli.write_text('#!/usr/bin/env bash\nset -euo pipefail\nexec python3 "$HOME/.local/share/lumina-updater/current/update.py" "$@"\n')
    cli.chmod(0o755)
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
    if start_timer:
        units = config / 'systemd/user'
        units.mkdir(parents=True, exist_ok=True)
        executable = str(cli).replace('\\', '\\\\').replace('"', '\\"').replace('%', '%%').replace('$', '$$')
        if '\n' in executable or '\r' in executable:
            raise ValueError('Invalid installation path.')
        (units / 'lumina-update.service').write_text('[Unit]\nDescription=Check Lumina release updates\n\n[Service]\nType=oneshot\nExecStart="' + executable + '" tick\nTimeoutStartSec=5min\n')
        (units / 'lumina-update.timer').write_text('[Unit]\nDescription=Keep Lumina updates available\n\n[Timer]\nOnBootSec=5min\nOnUnitActiveSec=2min\nRandomizedDelaySec=30s\n\n[Install]\nWantedBy=timers.target\n')
        subprocess.run(['systemctl', '--user', 'daemon-reload'], check=True, capture_output=True)
        subprocess.run(['systemctl', '--user', 'enable', '--now', 'lumina-update.timer'], check=True, capture_output=True)
    return release


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, default=Path(__file__).parent)
    parser.add_argument('--install-binary', type=Path, help='Replace a developer-built host only while sharing is off')
    args = parser.parse_args()
    if args.install_binary:
        install_binary(args.install_binary)
    else:
        with idle_install() as installation, restore_on_activation_failure(installation):
            activate(args.source)
