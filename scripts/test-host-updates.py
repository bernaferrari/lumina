#!/usr/bin/env python3
"""Exercise signed updates, real process locks, session deferral and recovery."""
import contextlib
import fcntl
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest
import xml.etree.ElementTree as ET
from unittest.mock import patch

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / 'omarchy'))
import update as updates
spec = importlib.util.spec_from_file_location('publisher', ROOT / 'scripts/publish-update.py')
publisher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(publisher)
spec = importlib.util.spec_from_file_location('installer', ROOT / 'omarchy/install-updater.py')
installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(installer)


def binary(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text('#!/usr/bin/env sh\nif [ "$1" = "--version" ]; then echo "lumina-host-agent ' + value + '"; else exit 1; fi\n')
    path.chmod(0o755)


class Harness(updates.Updater):
    def __init__(self, home, key):
        super().__init__(home, key)
        self.running = True
        self.protocol = True
        self.viewers = 0
        self.fail_version = None
        self.operations = []
        self.blocked_during_health = False

    def sharing_status(self):
        return {'running': self.running, 'serviceActive': self.running, 'updateGuard': self.protocol,
                'viewers': self.viewers, 'version': self.installed_version()}

    def service(self, action, *arguments):
        if action == 'is-active':
            return subprocess.CompletedProcess([], 0 if self.running else 3)
        self.operations.append(action)
        if action == 'stop':
            self.running = False
        elif action == 'start':
            self.running = True
        return subprocess.CompletedProcess([], 0)

    def healthy(self, expected):
        with open(self.config / 'update.lock', 'a+b') as connection:
            try:
                fcntl.flock(connection, fcntl.LOCK_SH | fcntl.LOCK_NB)
            except BlockingIOError:
                self.blocked_during_health = True
        if expected == self.fail_version:
            raise updates.UpdateError('Test startup failure')
        assert self.installed_version() == expected


class HostUpdates(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='lumina-update-test-')
        self.root = Path(self.temporary.name)
        self.home = self.root / "Home's space"
        self.home.mkdir()
        self.environment = patch.dict(os.environ, {'XDG_CONFIG_HOME': str(self.home / '.config'),
                                                   'XDG_CACHE_HOME': str(self.home / '.cache')})
        self.environment.start()
        self.key = self.root / 'key.pem'
        subprocess.run(['openssl', 'genpkey', '-algorithm', 'ED25519', '-out', self.key], check=True, capture_output=True)
        self.public = self.root / 'public.pem'
        self.public.write_bytes(publisher.public_bytes(self.key))
        self.updater = Harness(self.home, self.public)
        binary(self.updater.binary, '0.1.0')
        self.updater.cache.mkdir(parents=True)
        self.trust = self.home / '.config/lumina/sharing/identity/device-trust.json'
        self.trust.parent.mkdir(parents=True)
        self.trust.write_bytes(b'{"retained":"private paired device fixture"}')
        self.trust.chmod(0o600)
        self.create_release('0.2.0')
        self.download = patch.object(updates, 'download', self.fetch)
        self.download.start()
        self.platform = patch.object(updates.platform, 'machine', return_value='x86_64')
        self.platform.start()
        self.services = patch.object(updates, 'run', side_effect=self.execute)
        self.services.start()

    def tearDown(self):
        for item in (self.services, self.platform, self.download, self.environment):
            item.stop()
        self.temporary.cleanup()

    def execute(self, args, timeout=20):
        if str(args[0]) == 'systemctl':
            return subprocess.CompletedProcess(args, 3)
        return subprocess.run(list(map(str, args)), capture_output=True, text=True, timeout=timeout)

    def create_release(self, release_version):
        folder = self.root / 'payload/lumina-host'
        binary(folder / 'bin/lumina-host-agent', release_version)
        self.archive = self.root / f'lumina-host-linux-x86_64-{release_version}.tar.gz'
        with tarfile.open(self.archive, 'w:gz') as target:
            target.add(folder, arcname='lumina-host')
        document = {'schema': 'lumina.update/v1', 'version': release_version, 'channel': 'stable', 'artifacts': {'linux-x86_64': {
            'name': self.archive.name, 'size': self.archive.stat().st_size, 'sha256': updates.digest(self.archive),
            'url': f'https://github.com/{updates.REPOSITORY}/releases/download/v{release_version}/{self.archive.name}'}}}
        self.manifest = self.root / 'manifest.json'
        self.manifest.write_text(json.dumps(document))
        self.signature = publisher.sign(self.manifest, self.key)

    def fetch(self, url, limit, target=None):
        value = self.signature if url.endswith('.sig') else self.manifest.read_bytes() if url.endswith('.json') else self.archive.read_bytes()
        if target:
            Path(target).write_bytes(value)
        return value if not target else b''

    def stage(self):
        self.assertEqual('available', self.updater.perform('check')['state'])

    def test_update_gate_uses_the_same_xdg_config_rules_as_the_host(self):
        for configured in ('', 'relative-state', str(self.home / 'xdg-config')):
            with self.subTest(configured=configured), patch.dict(os.environ, {
                'XDG_CONFIG_HOME': configured, 'XDG_CACHE_HOME': configured,
            }):
                updater = updates.Updater(home=self.home)
                config = Path(configured) if Path(configured).is_absolute() else self.home / '.config'
                cache = Path(configured) if Path(configured).is_absolute() else self.home / '.cache'
                self.assertEqual(config / 'lumina', updater.config)
                self.assertEqual(cache / 'lumina/updates', updater.cache)
                with updater.lock('update.lock'):
                    with (config / 'lumina/update.lock').open('a+b') as lock:
                        with self.assertRaises(BlockingIOError):
                            fcntl.flock(lock, fcntl.LOCK_SH | fcntl.LOCK_NB)

    def test_signed_update_keeps_pairing_and_service_configuration(self):
        self.stage()
        self.assertEqual('current', self.updater.perform('apply')['state'])
        self.assertEqual('0.2.0', self.updater.installed_version())
        self.assertEqual(['stop', 'start'], self.updater.operations)
        self.assertTrue(self.updater.blocked_during_health)
        self.assertEqual(b'{"retained":"private paired device fixture"}', self.trust.read_bytes())
        self.assertEqual(0o600, self.trust.stat().st_mode & 0o777)
        self.assertFalse(self.updater.journal.exists())

    def test_control_only_and_authenticating_sessions_defer_without_stopping_host(self):
        self.stage()
        gate = self.updater.config / 'update.lock'
        self.updater.config.mkdir(parents=True, exist_ok=True)
        with open(gate, 'a+b') as connection:
            fcntl.flock(connection, fcntl.LOCK_SH | fcntl.LOCK_NB)
            result = self.updater.perform('apply')
            self.assertEqual('waiting', result['state'])
            self.assertTrue(result['pending'])
            self.assertEqual([], self.updater.operations)
            self.assertEqual('0.1.0', self.updater.installed_version())
        self.assertEqual('current', self.updater.perform('tick')['state'])
        self.assertEqual('0.2.0', self.updater.installed_version())

    def test_viewers_count_is_also_conservative(self):
        self.stage()
        self.updater.viewers = 1
        self.assertEqual('waiting', self.updater.perform('apply')['state'])
        self.assertEqual([], self.updater.operations)

    def test_old_hosts_require_sharing_off_once(self):
        self.stage()
        self.updater.protocol = False
        self.assertEqual('waiting', self.updater.perform('apply')['state'])
        self.assertEqual([], self.updater.operations)
        self.updater.running = False
        self.assertEqual('current', self.updater.perform('tick')['state'])
        self.assertFalse(self.updater.running)
        self.assertEqual([], self.updater.operations)

    def test_failed_start_restores_old_host_without_touching_pairing(self):
        self.stage()
        self.updater.fail_version = '0.2.0'
        self.assertEqual('error', self.updater.perform('apply')['state'])
        self.assertEqual('0.1.0', self.updater.installed_version())
        self.assertTrue(self.updater.running)
        self.assertEqual(['stop', 'start', 'stop', 'start'], self.updater.operations)
        self.assertEqual(0o600, self.trust.stat().st_mode & 0o777)

    def test_failed_update_activation_restores_the_entire_managed_install(self):
        for index, target in enumerate(self.updater.managed_files()[1:], 1):
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(f'original integration {index}')
        before = {path: path.read_bytes() for path in self.updater.managed_files()}
        integration = self.root / 'payload/lumina-host/omarchy/install-updater.py'
        integration.parent.mkdir()
        integration.write_text(f'''
def activate(source, home, start_timer):
    from pathlib import Path
    for target in {list(map(str, self.updater.managed_files()[1:]))!r}:
        Path(target).write_text('changed by activation')
    raise ValueError('integration could not activate')
''')
        self.create_release('0.2.0')
        self.stage()

        self.assertEqual('error', self.updater.perform('apply')['state'])
        self.assertEqual(before, {path: path.read_bytes() for path in before})
        self.assertFalse(self.updater.activation_dir.exists())
        self.assertTrue(self.updater.running)

    def test_crash_journal_recovers_before_new_work(self):
        import shutil
        self.updater.config.mkdir(parents=True, exist_ok=True)
        previous = self.updater.cache / 'previous-host'
        shutil.copyfile(self.updater.binary, previous)
        transaction = {'previousVersion': '0.1.0', 'previousSha256': updates.digest(previous), 'wasActive': True}
        updates.atomic_json(self.updater.journal, transaction)
        binary(self.updater.binary, '0.2.0')
        with open(self.updater.config / 'update.lock', 'a+b') as connection:
            fcntl.flock(connection, fcntl.LOCK_SH | fcntl.LOCK_NB)
            self.assertEqual('waiting', self.updater.perform('check')['state'])
            self.assertEqual([], self.updater.operations)
        self.updater.perform('check')
        self.assertEqual('0.1.0', self.updater.installed_version())
        self.assertFalse(self.updater.journal.exists())

    def test_forged_signature_and_tampered_manifest_are_rejected(self):
        self.signature = bytes(64)
        self.assertEqual('error', self.updater.perform('check')['state'])
        self.assertFalse((self.updater.cache / 'manifest.json').exists())
        self.assertEqual([], self.updater.operations)

    def test_damaged_download_never_replaces_host(self):
        self.stage()
        self.archive.write_bytes(b'partial download')
        self.assertEqual('error', self.updater.perform('apply')['state'])
        self.assertEqual('0.1.0', self.updater.installed_version())
        self.assertEqual([], self.updater.operations)

    def test_downgrades_and_equal_versions_are_not_offered(self):
        self.create_release('0.1.0')
        self.assertEqual('current', self.updater.perform('check')['state'])
        self.create_release('0.0.9')
        self.assertEqual('current', self.updater.perform('check')['state'])

    def test_automatic_is_opt_in_and_cancellation_removes_queue(self):
        self.assertFalse(self.updater.state()['automatic'])
        self.assertTrue(self.updater.perform('automatic', 'on')['automatic'])
        self.stage()
        self.updater.viewers = 1
        self.updater.perform('apply')
        self.assertFalse(self.updater.perform('cancel')['pending'])
        self.updater.viewers = 0
        self.updater.perform('tick')
        self.assertEqual('0.1.0', self.updater.installed_version())

    def test_paths_links_and_wrong_artifacts_are_rejected(self):
        for name, kind in [('../evil', tarfile.REGTYPE), ('/evil', tarfile.REGTYPE), ('lumina-host/link', tarfile.SYMTYPE)]:
            archive = self.root / 'unsafe.tar'
            with tarfile.open(archive, 'w') as target:
                entry = tarfile.TarInfo(name)
                entry.type = kind
                entry.linkname = '/etc/passwd'
                target.addfile(entry)
            with self.assertRaises(updates.UpdateError):
                updates.unpack(archive, self.root / 'unsafe')
        document = json.loads(self.manifest.read_bytes())
        document['artifacts']['linux-x86_64']['url'] = 'https://attacker.example/host'
        with self.assertRaises(updates.UpdateError):
            updates.artifact_for(document, 'x86_64')

    def test_unpublished_releases_are_a_normal_state(self):
        import urllib.error
        with patch.object(updates, 'download', side_effect=urllib.error.HTTPError(updates.FEED, 404, '', {}, None)):
            self.assertEqual('current', self.updater.perform('check')['state'])
        self.assertEqual([], self.updater.operations)

    def test_apply_discovers_release_when_no_prior_check_exists(self):
        self.assertEqual('current', self.updater.perform('apply')['state'])
        self.assertEqual('0.2.0', self.updater.installed_version())

    def test_invalid_signed_manifest_is_rejected_without_service_changes(self):
        self.manifest.write_text('[]')
        self.signature = publisher.sign(self.manifest, self.key)
        self.assertEqual('error', self.updater.perform('check')['state'])
        self.assertEqual([], self.updater.operations)
        self.assertEqual('0.1.0', self.updater.installed_version())

    def test_reinstall_recovers_after_killed_activation(self):
        current = self.home / '.local/share/lumina-updater/current'
        current.parent.mkdir(parents=True)
        current.symlink_to('previous-release')
        interrupted = r"""
import importlib.util
import os
from pathlib import Path
import signal
import subprocess
import sys

root, home = map(Path, sys.argv[1:])
sys.path.insert(0, str(root / 'omarchy'))
import update
update.run = lambda args: subprocess.CompletedProcess(args, 3)
spec = importlib.util.spec_from_file_location('installer', root / 'omarchy/install-updater.py')
installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(installer)
with installer.idle_install(home) as installing, installing.activation():
    installing.binary.write_text('replacement')
    current = home / '.local/share/lumina-updater/current'
    current.unlink()
    current.symlink_to('replacement-release')
    os.kill(os.getpid(), signal.SIGKILL)
"""
        result = subprocess.run([sys.executable, '-c', interrupted, ROOT, self.home], check=False)
        self.assertEqual(result.returncode, -9)
        self.assertEqual(current.readlink(), Path('replacement-release'))
        journal = self.updater.cache / 'install-activation/journal.json'
        self.assertTrue(journal.exists())

        def systemctl(args, **kwargs):
            if str(args[0]) == 'systemctl' and args[-1] == 'daemon-reload':
                return subprocess.CompletedProcess(args, 0)
            return self.execute(args, **kwargs)

        with patch.object(updates, 'run', side_effect=systemctl), installer.idle_install(self.home):
            self.assertEqual(self.updater.installed_version(), '0.1.0')
            self.assertEqual(current.readlink(), Path('previous-release'))
            self.assertFalse(journal.exists())

    def test_runtime_install_uses_versioned_files_and_retains_user_state(self):
        plugins = self.home / '.config/omarchy/plugins'
        old = plugins / 'lumina'
        old.mkdir(parents=True)
        (old / 'old.qml').write_text('original')
        release = installer.activate(ROOT / 'omarchy', self.home, start_timer=False)
        current = self.home / '.local/share/lumina-updater/current'
        self.assertEqual(release.resolve(), current.resolve())
        self.assertEqual((release / 'plugin').resolve(), old.resolve())
        self.assertEqual('original', (current.parent / 'previous-plugin/old.qml').read_text())
        self.assertEqual(self.trust.read_bytes(), b'{"retained":"private paired device fixture"}')
        self.assertEqual(release, installer.activate(ROOT / 'omarchy', self.home, start_timer=False))

    def test_wrong_publisher_key_cannot_sign_releases(self):
        with self.assertRaises(ValueError):
            publisher.release_assets(self.root / 'out', '0.2.0', self.key, [self.archive])

    def test_signed_mac_feed_and_linux_release_preserve_previous_mac_update(self):
        mac = self.root / 'Lumina-0.2.0.dmg'
        mac.write_bytes(b'fixture only: not a distributable macOS package')
        first = self.root / 'first-release'
        second = self.root / 'second-release'
        with patch.object(publisher, 'PUBLIC_KEY', self.public):
            publisher.release_assets(first, '0.2.0', self.key, [self.archive], mac)
            self.create_release('0.3.0')
            publisher.release_assets(second, '0.3.0', self.key, [self.archive], previous_appcast=first / 'appcast.xml')
            self.assertEqual((first / 'appcast.xml').read_bytes(), (second / 'appcast.xml').read_bytes())
            manifest = updates.verify_manifest((second / 'lumina-update.json').read_bytes(),
                (second / 'lumina-update.json.sig').read_bytes(), self.public)
            self.assertEqual('0.3.0', manifest['version'])
            enclosure = ET.parse(first / 'appcast.xml').find('./channel/item/enclosure')
            import base64
            signature = self.root / 'mac-signature'
            signature.write_bytes(base64.b64decode(enclosure.attrib['{' + publisher.SPARKLE + '}edSignature']))
            checked = subprocess.run(['openssl', 'pkeyutl', '-verify', '-pubin', '-inkey', self.public,
                '-rawin', '-in', mac, '-sigfile', signature], capture_output=True)
            self.assertEqual(0, checked.returncode)
            (first / 'appcast.xml').write_bytes(b'tampered feed')
            with self.assertRaises(subprocess.CalledProcessError):
                publisher.release_assets(second, '0.3.0', self.key, [self.archive], previous_appcast=first / 'appcast.xml')

    def test_source_reinstall_is_atomic_and_refuses_active_or_connecting_host(self):
        candidate = self.root / 'source-host'
        binary(candidate, '0.3.0')
        original = self.updater.binary.read_bytes()
        active = subprocess.CompletedProcess([], 0)
        with patch.object(updates, 'run', return_value=active):
            with self.assertRaises(ValueError):
                installer.install_binary(candidate, self.home)
        self.assertEqual(original, self.updater.binary.read_bytes())
        with open(self.updater.config / 'update.lock', 'a+b') as connection:
            fcntl.flock(connection, fcntl.LOCK_SH | fcntl.LOCK_NB)
            with self.assertRaises(ValueError):
                installer.install_binary(candidate, self.home)
        self.assertEqual(original, self.updater.binary.read_bytes())
        installer.install_binary(candidate, self.home)
        self.assertEqual('0.3.0', self.updater.installed_version())
        self.assertEqual(0o755, self.updater.binary.stat().st_mode & 0o777)
        self.assertEqual(b'{"retained":"private paired device fixture"}', self.trust.read_bytes())


if __name__ == '__main__':
    unittest.main(verbosity=2)
