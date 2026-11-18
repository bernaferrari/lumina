#!/usr/bin/env python3
"""Signed GitHub release updates for the per-user Lumina Linux sharing host."""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tarfile
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import importlib.util

REPOSITORY = 'bernaferrari/lumina'
FEED = f'https://github.com/{REPOSITORY}/releases/latest/download/lumina-update.json'
UNIT = 'lumina-sharing.service'
MAX_BUNDLE = 256 * 1024 * 1024


class UpdateError(Exception):
    pass


def version(value):
    if not isinstance(value, str) or not re.fullmatch(r'(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)', value):
        raise UpdateError('The release has an invalid version.')
    return tuple(map(int, value.split('.')))


def digest(path):
    with open(path, 'rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def atomic_json(path, document):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    fd, name = tempfile.mkstemp(dir=path.parent, prefix='.update-')
    try:
        with os.fdopen(fd, 'w') as target:
            json.dump(document, target)
            target.flush()
            os.fsync(target.fileno())
        os.replace(name, path)
        directory = os.open(path.parent, os.O_RDONLY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        Path(name).unlink(missing_ok=True)


def flush_directory(path):
    directory = os.open(path, os.O_RDONLY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


def read_json(path, default):
    try:
        return json.loads(path.read_text())
    except FileNotFoundError:
        return default


def run(args, timeout=20):
    return subprocess.run(list(map(str, args)), capture_output=True, text=True, timeout=timeout)


def download(url, limit, target=None):
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme != 'https' or parsed.netloc != 'github.com' or not parsed.path.startswith(f'/{REPOSITORY}/releases/'):
        raise UpdateError('The release download address is invalid.')
    request = urllib.request.Request(url, headers={'User-Agent': 'Lumina-Updater/1'})
    with urllib.request.urlopen(request, timeout=30) as response:
        final = urllib.parse.urlsplit(response.url)
        if final.scheme != 'https' or final.hostname not in ('github.com', 'release-assets.githubusercontent.com', 'objects.githubusercontent.com'):
            raise UpdateError('The release download was redirected to an unexpected server.')
        received = 0
        chunks = []
        with open(target, 'wb') if target else contextlib.nullcontext(None) as output:
            while chunk := response.read(64 * 1024):
                received += len(chunk)
                if received > limit:
                    raise UpdateError('The release download is larger than expected.')
                if output:
                    output.write(chunk)
                else:
                    chunks.append(chunk)
        return b''.join(chunks)


def verify_manifest(payload, signature, public_key):
    if len(payload) > 128 * 1024 or len(signature) != 64:
        raise UpdateError('The release signature is invalid.')
    with tempfile.TemporaryDirectory(prefix='lumina-signature-') as directory:
        root = Path(directory)
        (root / 'manifest').write_bytes(payload)
        (root / 'signature').write_bytes(signature)
        checked = run(['openssl', 'pkeyutl', '-verify', '-pubin', '-inkey', public_key,
                       '-rawin', '-in', root / 'manifest', '-sigfile', root / 'signature'])
        if checked.returncode:
            raise UpdateError('The release could not be verified. Nothing was installed.')
    document = json.loads(payload)
    if not isinstance(document, dict) or document.get('schema') != 'lumina.update/v1' or document.get('channel') != 'stable':
        raise UpdateError('This is not a supported stable release.')
    version(document.get('version'))
    return document


def artifact_for(document, architecture):
    architecture = {'arm64': 'aarch64', 'amd64': 'x86_64'}.get(architecture, architecture)
    artifacts = document.get('artifacts', {})
    artifact = artifacts.get('linux-' + architecture) if isinstance(artifacts, dict) else None
    if not isinstance(artifact, dict):
        raise UpdateError('There is no release for this computer yet.')
    name = artifact.get('name', '')
    expected = f'lumina-host-linux-{architecture}-{document["version"]}.tar.gz'
    if name != expected or artifact.get('url') != f'https://github.com/{REPOSITORY}/releases/download/v{document["version"]}/{name}':
        raise UpdateError('The release artifact does not match its version.')
    size = artifact.get('size')
    checksum = artifact.get('sha256')
    if type(size) is not int or not 0 < size <= MAX_BUNDLE or not isinstance(checksum, str) or not re.fullmatch('[0-9a-f]{64}', checksum):
        raise UpdateError('The release artifact metadata is invalid.')
    return artifact


def unpack(archive, destination):
    with tarfile.open(archive) as bundle:
        entries = bundle.getmembers()
        if len(entries) > 300 or sum(item.size for item in entries) > 512 * 1024 * 1024:
            raise UpdateError('The release archive is larger than expected.')
        for entry in entries:
            name = Path(entry.name)
            if name.is_absolute() or '..' in name.parts or name.parts[:1] != ('lumina-host',) or not (entry.isfile() or entry.isdir()):
                raise UpdateError('The release archive contains an unsafe entry.')
        bundle.extractall(destination, filter='data')
    root = destination / 'lumina-host'
    binary = root / 'bin/lumina-host-agent'
    if not binary.is_file() or not os.access(binary, os.X_OK):
        raise UpdateError('The release host is missing.')
    return root


def xdg_home(variable, fallback):
    configured = Path(os.environ.get(variable, ''))
    return configured if configured.is_absolute() else fallback


def copy_path(source, destination):
    if source.exists() or source.is_symlink():
        destination.parent.mkdir(parents=True, exist_ok=True)
    if source.is_symlink():
        destination.symlink_to(os.readlink(source))
    elif source.is_dir():
        shutil.copytree(source, destination, symlinks=True)
    elif source.exists():
        shutil.copy2(source, destination)


def sync_path(path):
    if path.is_symlink():
        return
    if path.is_dir():
        for entry in path.iterdir():
            sync_path(entry)
        flush_directory(path)
    elif path.is_file():
        with path.open('rb') as saved:
            os.fsync(saved.fileno())


def finish_activation(transaction_dir):
    (transaction_dir / 'journal.json').unlink()
    flush_directory(transaction_dir)
    shutil.rmtree(transaction_dir)
    flush_directory(transaction_dir.parent)


class Updater:
    def __init__(self, home=None, public_key=None):
        self.home = Path(home or Path.home())
        self.config = xdg_home('XDG_CONFIG_HOME', self.home / '.config') / 'lumina'
        self.cache = xdg_home('XDG_CACHE_HOME', self.home / '.cache') / 'lumina/updates'
        self.binary = self.home / '.local/bin/lumina-host-agent'
        adjacent = Path(__file__).with_name('update-public.pem')
        self.key = Path(public_key or (adjacent if adjacent.is_file() else Path(__file__).parent.parent / 'distribution/updates/update-public.pem'))
        self.state_path = self.cache / 'state.json'
        self.journal = self.cache / 'transaction.json'
        self.activation_dir = self.cache / 'install-activation'
        self.preferences = self.config / 'updates.json'

    def state(self):
        return read_json(self.state_path, {'state': 'unchecked', 'message': 'Check for updates', 'automatic': False}) | {
            'automatic': read_json(self.preferences, {}).get('automatic', False),
            'installed': self.installed_version(),
        }

    def record(self, state, message, **extra):
        value = self.state() | {'state': state, 'message': message, 'checkedAt': int(time.time())} | extra
        atomic_json(self.state_path, value)
        return value

    def installed_version(self):
        if not self.binary.is_file():
            return None
        result = run([self.binary, '--version'])
        match = re.fullmatch(r'lumina-host-agent (\d+\.\d+\.\d+)\s*', result.stdout)
        return match[1] if result.returncode == 0 and match else None

    @contextlib.contextmanager
    def lock(self, name):
        self.config.mkdir(parents=True, exist_ok=True, mode=0o700)
        with open(self.config / name, 'a+b') as lock:
            os.chmod(lock.name, 0o600)
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            yield

    def check(self):
        try:
            payload = download(FEED, 128 * 1024)
            signature = download(FEED + '.sig', 64)
        except urllib.error.HTTPError as error:
            if error.code == 404:
                return self.record('current', 'No updates published yet.')
            raise
        document = verify_manifest(payload, signature, self.key)
        artifact_for(document, platform.machine())
        current = self.installed_version()
        if current is None:
            raise UpdateError('Install Lumina’s sharing host before updating.')
        if version(document['version']) <= version(current):
            return self.record('current', 'Lumina is up to date.', available=None)
        self.cache.mkdir(parents=True, exist_ok=True, mode=0o700)
        # Preserve the original signed bytes, not a reserialized JSON document.
        (self.cache / 'manifest.json').write_bytes(payload)
        (self.cache / 'manifest.sig').write_bytes(signature)
        return self.record('available', f'Lumina {document["version"]} is available.', available=document['version'])

    def stage(self):
        document = verify_manifest((self.cache / 'manifest.json').read_bytes(), (self.cache / 'manifest.sig').read_bytes(), self.key)
        artifact = artifact_for(document, platform.machine())
        target = self.cache / 'staged.tar.gz'
        if not target.is_file() or target.stat().st_size != artifact['size'] or digest(target) != artifact['sha256']:
            temporary = target.with_suffix('.download')
            try:
                download(artifact['url'], artifact['size'], temporary)
                if temporary.stat().st_size != artifact['size'] or digest(temporary) != artifact['sha256']:
                    raise UpdateError('The update download is incomplete or damaged. Try again.')
                os.replace(temporary, target)
            finally:
                temporary.unlink(missing_ok=True)
        return document, target

    def service(self, *arguments):
        return run(['systemctl', '--user', *arguments, UNIT])

    def sharing_status(self):
        result = run([self.binary, 'share', 'status'])
        if result.returncode:
            raise UpdateError('Couldn’t check sharing. Nothing was changed.')
        return json.loads(result.stdout)

    def healthy(self, expected):
        # No stale state: share status checks its pid against systemd's current MainPID.
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            status = self.sharing_status()
            if status.get('running') and status.get('updateGuard') and status.get('version') == expected:
                return
            time.sleep(0.25)
        raise UpdateError('The updated host could not start.')

    def replace_binary(self, source):
        fd, name = tempfile.mkstemp(dir=self.binary.parent, prefix='.lumina-host-')
        os.close(fd)
        try:
            shutil.copyfile(source, name)
            os.chmod(name, 0o755)
            with open(name, 'rb') as binary:
                os.fsync(binary.fileno())
            os.replace(name, self.binary)
            flush_directory(self.binary.parent)
        finally:
            Path(name).unlink(missing_ok=True)

    def managed_files(self):
        config = self.config.parent
        root = self.home / '.local/share/lumina-updater'
        bin_dir = self.binary.parent
        units = config / 'systemd/user'
        return (
            self.binary, root / 'current', root / 'previous-plugin',
            bin_dir / 'lumina-update', bin_dir / 'lumina-omarchy', config / 'omarchy/plugins/lumina',
            units / 'lumina-update.service', units / 'lumina-update.timer',
        )

    def recover_pending_activation(self):
        if self.journal.exists():
            self.restore_legacy_update(read_json(self.journal, {}))
        transaction = read_json(self.activation_dir / 'journal.json', None)
        if transaction is None:
            if self.activation_dir.exists():
                shutil.rmtree(self.activation_dir)
            return
        if transaction.get('wasActive') and self.service('stop').returncode:
            raise UpdateError('Couldn’t stop the failed update for recovery.')
        timer = ['systemctl', '--user']
        unit = 'lumina-update.timer'
        manages_timer = transaction.get('managesTimer', True)
        if manages_timer:
            if not transaction['active']:
                run([*timer, 'stop', unit])
            if not transaction['enabled']:
                run([*timer, 'disable', unit])
        for index, name in reversed(list(enumerate(transaction['targets']))):
            target = Path(name)
            backup = self.activation_dir / str(index)
            if target.is_dir() and not target.is_symlink():
                shutil.rmtree(target)
            else:
                target.unlink(missing_ok=True)
            copy_path(backup, target)
            sync_path(target)
            if target.parent.is_dir():
                flush_directory(target.parent)
        if manages_timer:
            commands = [['daemon-reload']]
            if transaction['enabled']:
                commands.append(['enable', unit])
            if transaction['active']:
                commands.append(['start', unit])
            for args in commands:
                if run([*timer, *args]).returncode:
                    raise UpdateError('Installation recovery could not restore the updater timer. Try the installer again.')
        if transaction.get('wasActive'):
            if self.service('start').returncode:
                raise UpdateError('The previous host was restored but could not restart.')
            self.healthy(transaction['previousVersion'])
        finish_activation(self.activation_dir)

    @contextlib.contextmanager
    def activation(self, was_active=False, manages_timer=True):
        """Journal the complete managed installation before changing it."""
        managed = self.managed_files()
        timer = ['systemctl', '--user']
        unit = 'lumina-update.timer'
        self.activation_dir.mkdir(mode=0o700, parents=True)
        for index, source in enumerate(managed):
            copy_path(source, self.activation_dir / str(index))
        sync_path(self.activation_dir)
        atomic_json(self.activation_dir / 'journal.json', {
            'targets': [str(path) for path in managed],
            'wasActive': was_active,
            'previousVersion': self.installed_version() if was_active else None,
            'managesTimer': manages_timer,
            'enabled': manages_timer and run([*timer, 'is-enabled', '--quiet', unit]).returncode == 0,
            'active': manages_timer and run([*timer, 'is-active', '--quiet', unit]).returncode == 0,
        })
        flush_directory(self.activation_dir.parent)
        try:
            yield
            for target in managed:
                sync_path(target)
                if target.parent.is_dir():
                    flush_directory(target.parent)
        except BaseException:
            self.recover_pending_activation()
            raise
        else:
            finish_activation(self.activation_dir)

    def restore_legacy_update(self, transaction):
        # The saved binary is pinned in the journal and never comes from the network.
        previous = self.cache / 'previous-host'
        if not previous.is_file() or digest(previous) != transaction['previousSha256']:
            raise UpdateError('Update recovery needs attention: the previous host is missing.')
        if self.service('stop').returncode:
            raise UpdateError('Couldn’t stop the failed update for recovery.')
        self.replace_binary(previous)
        runtime = transaction.get('previousRuntime')
        if runtime:
            current = self.home / '.local/share/lumina-updater/current'
            temporary = current.with_name('.current-restore')
            temporary.unlink(missing_ok=True)
            temporary.symlink_to(runtime)
            os.replace(temporary, current)
        if transaction['wasActive'] and self.service('start').returncode:
            raise UpdateError('The previous host was restored but could not restart.')
        if transaction['wasActive']:
            self.healthy(transaction['previousVersion'])
        self.finish_transaction()

    def finish_transaction(self):
        # Make journal removal durable before discarding its recovery binary.
        self.journal.unlink(missing_ok=True)
        flush_directory(self.cache)
        (self.cache / 'previous-host').unlink(missing_ok=True)

    def apply(self):
        document, archive = self.stage()
        if version(document['version']) <= version(self.installed_version()):
            return self.record('current', 'Lumina is up to date.', pending=False)
        self.record('downloaded', 'Update downloaded. Waiting for your session to end.', pending=True, available=document['version'])
        try:
            with self.lock('update.lock'):
                status = self.sharing_status()
                status['serviceActive'] = self.service('is-active', '--quiet').returncode == 0
                if status.get('serviceActive') and (not status.get('running') or not status.get('updateGuard')):
                    return self.record('waiting', 'Turn sharing off once to install this update.', pending=True)
                if status.get('viewers', 0):
                    return self.record('waiting', 'Update ready. It will install after your session ends.', pending=True)
                # Refuse unmanaged executables and competing legacy services.
                for unit in ('lumina-host-agent.service', 'lumina-native-cpu.service'):
                    if run(['systemctl', '--user', 'is-active', '--quiet', unit]).returncode == 0:
                        raise UpdateError('This host is managed by another installer. Update it using that installer.')
                if self.binary.is_symlink() or not self.binary.is_file():
                    raise UpdateError('Use your package manager to update this installation.')
                with tempfile.TemporaryDirectory(dir=self.cache, prefix='bundle-') as temporary:
                    root = unpack(archive, Path(temporary))
                    candidate = root / 'bin/lumina-host-agent'
                    reported = run([candidate, '--version'])
                    if reported.returncode or reported.stdout.strip() != 'lumina-host-agent ' + document['version']:
                        raise UpdateError('The downloaded host does not match the release.')
                    was_active = bool(status.get('serviceActive'))
                    try:
                        with self.activation(was_active=was_active, manages_timer=False):
                            if was_active and self.service('stop').returncode:
                                raise UpdateError('Couldn’t pause the idle host for its update.')
                            self.replace_binary(candidate)
                            if was_active:
                                if self.service('start').returncode:
                                    raise UpdateError('The updated host could not start.')
                                self.healthy(document['version'])
                            integration = root / 'omarchy/install-updater.py'
                            if integration.is_file():
                                spec = importlib.util.spec_from_file_location('lumina_update_installer', integration)
                                installer = importlib.util.module_from_spec(spec)
                                spec.loader.exec_module(installer)
                                installer.activate(root / 'omarchy', self.home, start_timer=False)
                    except (OSError, UpdateError, subprocess.SubprocessError, ValueError):
                        if (self.activation_dir / 'journal.json').exists():
                            raise
                        return self.record('error', 'The update couldn’t start. Your previous version was restored.', pending=False)
                    return self.record('current', f'Updated to Lumina {document["version"]}.', pending=False, available=None)
        except BlockingIOError:
            return self.record('waiting', 'Update ready. It will install after your session ends.', pending=True)

    def perform(self, command, automatic=None):
        if command == 'status':
            return self.state()
        try:
            with self.lock('update-action.lock'):
                if self.journal.exists() or self.activation_dir.exists():
                    try:
                        with self.lock('update.lock'):
                            self.recover_pending_activation()
                    except BlockingIOError:
                        return self.record('waiting', 'Recovery will continue after your session ends.')
                if command == 'automatic':
                    atomic_json(self.preferences, {'automatic': automatic == 'on'})
                    return self.record('unchecked', 'Automatic updates on.' if automatic == 'on' else 'Automatic updates off.')
                if command == 'cancel':
                    return self.record('available', 'Update postponed.', pending=False)
                if command == 'apply' and not (self.cache / 'manifest.json').is_file():
                    checked = self.check()
                    if checked['state'] != 'available':
                        return checked
                if command == 'apply' or command == 'tick' and self.state().get('pending'):
                    return self.apply()
                if command == 'tick' and self.state().get('state') != 'unchecked' and time.time() - self.state().get('checkedAt', 0) < 3600:
                    return self.state()
                checked = self.check()
                if command == 'tick' and self.state()['automatic'] and checked['state'] == 'available':
                    return self.apply()
                return checked
        except BlockingIOError:
            return self.state() | {'message': 'An update check is already running.'}
        except UpdateError as error:
            return self.record('error', str(error))
        except (OSError, ValueError, subprocess.SubprocessError, urllib.error.URLError):
            # Technical output must never include credentials or escape into the bar panel.
            return self.record('error', 'Couldn’t complete the update. Try again; your pairing is kept.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['check', 'status', 'apply', 'tick', 'automatic', 'cancel'])
    parser.add_argument('automatic', nargs='?', choices=['on', 'off'])
    args = parser.parse_args()
    if platform.system() != 'Linux':
        parser.error('This updater is for Linux hosts.')
    value = Updater().perform(args.command, args.automatic)
    print(json.dumps(value))
    return 1 if value.get('state') == 'error' else 0


if __name__ == '__main__':
    raise SystemExit(main())
