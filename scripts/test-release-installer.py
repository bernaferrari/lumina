#!/usr/bin/env python3
"""Exercise signed bootstrap failures before any release code is executed."""
import ast
import hashlib
import io
import json
import os
import shutil
import sys
from pathlib import Path
import subprocess
import tarfile
import tempfile
from types import SimpleNamespace

REPO = Path(__file__).resolve().parents[1]
shell = (REPO / 'omarchy/install.sh').read_text()
source = shell.split("python3 - <<'LUMINA_BOOTSTRAP'\n", 1)[1].rsplit('\nLUMINA_BOOTSTRAP', 1)[0]
namespace = {'__name__': 'bootstrap_test'}
exec(compile(source, 'install.sh', 'exec'), namespace)
assert namespace['PUBLIC_KEY'] == (REPO / 'distribution/updates/update-public.pem').read_text()
bootstrap = ast.parse(source)
updater = ast.parse((REPO / 'omarchy/update.py').read_text())
for definition in bootstrap.body:
    if isinstance(definition, ast.FunctionDef) and definition.name != 'main':
        original = next(n for n in updater.body if getattr(n, 'name', None) == definition.name)
        assert ast.dump(original, include_attributes=False) == ast.dump(definition, include_attributes=False), definition.name

with tempfile.TemporaryDirectory(prefix='lumina-bootstrap-test-') as directory:
    root = Path(directory)
    private = root / 'private.pem'
    public = root / 'public.pem'
    subprocess.run(['openssl', 'genpkey', '-algorithm', 'ED25519', '-out', private], check=True, capture_output=True)
    subprocess.run(['openssl', 'pkey', '-in', private, '-pubout', '-out', public], check=True, capture_output=True)
    namespace['PUBLIC_KEY'] = public.read_text()  # Fixture only; the production key has no override.
    namespace['platform'] = SimpleNamespace(system=lambda: 'Linux', machine=lambda: 'x86_64')
    marker = root / 'executed'
    os.environ.pop('LUMINA_REF', None)  # Latest-release cases first, whatever the caller's shell has.
    os.environ['LUMINA_TEST_MARKER'] = str(marker)

    def bundle(unsafe=False, missing=False, installer_exit=0):
        output = io.BytesIO()
        with tarfile.open(fileobj=output, mode='w:gz') as archive:
            entries = [('lumina-host/bin/lumina-host-agent', b'#!/bin/sh\nexit 0\n', 0o755)]
            if not missing:
                entries.append(('lumina-host/omarchy/install-release.py',
                                ('import os,pathlib\npathlib.Path(os.environ["LUMINA_TEST_MARKER"]).write_text("verified")\n'
                                 + ('print("Installed. Keyboard and mouse control need permission.")\nprint("Run: lumina-omarchy setup-input")\n' if installer_exit == 2 else '')
                                 + f'raise SystemExit({installer_exit})\n').encode(), 0o644))
            if unsafe:
                entries.append(('lumina-host/../escape', b'unsafe', 0o644))
            for name, data, mode in entries:
                entry = tarfile.TarInfo(name)
                entry.size, entry.mode = len(data), mode
                archive.addfile(entry, io.BytesIO(data))
        return output.getvalue()

    def attempt(name, *, corrupt_signature=False, corrupt_bundle=False, unsafe=False,
                missing=False, wrong_size=False, unsupported=False, installer_exit=0):
        marker.unlink(missing_ok=True)
        archive = bundle(unsafe, missing, installer_exit)
        artifact = {'name': 'lumina-host-linux-x86_64-1.2.3.tar.gz',
                    'url': 'https://github.com/bernaferrari/lumina/releases/download/v1.2.3/lumina-host-linux-x86_64-1.2.3.tar.gz',
                    'size': len(archive) + int(wrong_size), 'sha256': hashlib.sha256(archive).hexdigest()}
        manifest = json.dumps({'schema': 'lumina.update/v1', 'channel': 'stable',
                               'version': '1.2.3', 'artifacts': {'linux-x86_64': artifact}}).encode()
        (root / 'manifest').write_bytes(manifest)
        subprocess.run(['openssl', 'pkeyutl', '-sign', '-inkey', private, '-rawin',
                        '-in', root / 'manifest', '-out', root / 'signature'], check=True, capture_output=True)
        signature = (root / 'signature').read_bytes()
        if corrupt_signature:
            signature = bytes([signature[0] ^ 1]) + signature[1:]
        if corrupt_bundle:
            archive = archive[:-1] + bytes([archive[-1] ^ 1])
        def download(url, limit, target=None):
            value = manifest if url == namespace['FEED'] else signature if url == namespace['FEED'] + '.sig' else archive
            assert len(value) <= limit
            if target:
                Path(target).write_bytes(value)
                return b''
            return value
        namespace['download'] = download
        namespace['platform'].machine = lambda: 'unsupported' if unsupported else 'x86_64'
        try:
            if name == 'needs input permission':
                namespace['__name__'] = '__main__'
                try:
                    exec(compile(ast.Module(body=[bootstrap.body[-1]], type_ignores=[]), 'install.sh', 'exec'), namespace)
                except SystemExit as status:
                    assert status.code == 2, f'Expected actionable exit2, got {status.code!r}'
                else:
                    raise AssertionError('Bootstrap must preserve readiness exit2')
                finally:
                    namespace['__name__'] = 'bootstrap_test'
            else:
                namespace['main']()
        except (namespace['UpdateError'], ValueError, OSError):
            assert name != 'valid', name
        else:
            assert name in ('valid', 'needs input permission'), name
        assert marker.exists() == (name in ('valid', 'needs input permission')), name
    attempt('valid')
    attempt('needs input permission', installer_exit=2)
    attempt('signature', corrupt_signature=True)
    attempt('checksum', corrupt_bundle=True)
    attempt('size', wrong_size=True)
    attempt('traversal', unsafe=True)
    attempt('missing installer', missing=True)
    attempt('architecture', unsupported=True)
    # LUMINA_REF pins one signed release: its own feed, and its manifest must match the tag.
    latest_feed = namespace['FEED']
    for pinned, name in (('v1.2.3', 'valid'), ('v1.2.4', 'pinned version mismatch'), ('main', 'branch pin')):
        os.environ['LUMINA_REF'] = pinned
        # The fake serves the signed manifest only at the pinned release address.
        namespace['FEED'] = f'https://github.com/bernaferrari/lumina/releases/download/{pinned}/lumina-update.json'
        attempt(name)
    namespace['FEED'] = latest_feed
    del os.environ['LUMINA_REF']
    del os.environ['LUMINA_TEST_MARKER']

print('Release bootstrap passed: pinned key, updater parity, signed install, release pinning and fail-closed cases.')

# Run the authenticated installer as a separate process with disposable state and
# privileged/service commands stubbed. Its locks and filesystem changes are real.
with tempfile.TemporaryDirectory(prefix='lumina-release-install-test-') as directory:
    root = Path(directory)
    bundle = root / 'bundle with spaces/lumina-host'
    shutil.copytree(REPO / 'omarchy', bundle / 'omarchy', ignore=shutil.ignore_patterns('__pycache__'))
    shutil.copy2(REPO / 'distribution/updates/update-public.pem', bundle / 'omarchy/update-public.pem')
    (bundle / 'release.json').write_text(json.dumps({'version': '1.2.3', 'architecture': 'x86_64'}))
    binary = bundle / 'bin/lumina-host-agent'
    binary.parent.mkdir()
    binary.write_text('''#!/usr/bin/env python3
import json,os,sys
if sys.argv[1:] == ['--version']:
 print('lumina-host-agent 1.2.3'); sys.exit(0)
if sys.argv[1:] == ['doctor', '--json']:
 blocked = os.environ.get('INPUT_BLOCKED') == '1'
 print(json.dumps({'schema_version':1,'checks':[{'id':'uinput_access','status':'blocked' if blocked else 'present'}]}))
 sys.exit(1 if blocked else 0)
print('{"running":false,"port":4435}')
''')
    binary.chmod(0o755)
    commands = root / 'commands'
    commands.mkdir()
    log = root / 'commands.log'
    for name in ('sudo', 'pacman', 'omarchy', 'omarchy-shell', 'systemctl', 'ufw'):
        stub = commands / name
        stub.write_text('#!/bin/bash\nprintf "%s\\n" "' + name + ' $*" >> "$TEST_LOG"\n' +
                        ('[[ "${ACTIVE_HOST:-0}" == 1 ]]; exit $?' if name == 'systemctl' else
                         '[[ "${DENY_SUDO:-0}" == 0 ]]' if name == 'sudo' else 'exit 0') + '\n')
        # Non-admission systemctl commands succeed to exercise timer activation.
        if name == 'systemctl':
            stub.write_text(stub.read_text().replace('[[ "${ACTIVE_HOST:-0}" == 1 ]]; exit $?',
                'if [[ "$*" == *is-active* ]]; then [[ "${ACTIVE_HOST:-0}" == 1 ]]; else exit 0; fi'))
        stub.chmod(0o755)
    wrapper = 'import platform,runpy,sys; platform.system=lambda:"Linux"; platform.machine=lambda:"x86_64"; sys.path.insert(0,sys.argv[1]); sys.argv=sys.argv[2:]; runpy.run_path(sys.argv[0],run_name="__main__")'
    for scenario in ('active', 'denied', 'ready', 'input-blocked'):
        home = root / scenario
        target = home / '.local/bin/lumina-host-agent'
        target.parent.mkdir(parents=True)
        target.write_text('original host')
        trust = home / '.config/lumina/config.json.trusted-devices'
        trust.parent.mkdir(parents=True)
        trust.write_bytes(b'preserve paired identity')
        log.write_text('')
        env = dict(os.environ, HOME=str(home), XDG_CONFIG_HOME=str(home / '.config'),
                   XDG_CACHE_HOME=str(home / '.cache'), PATH=f'{commands}:{os.environ["PATH"]}',
                   TEST_LOG=str(log), ACTIVE_HOST='1' if scenario == 'active' else '0',
                   DENY_SUDO='1' if scenario == 'denied' else '0',
                   INPUT_BLOCKED='1' if scenario == 'input-blocked' else '0', PYTHONDONTWRITEBYTECODE='1')
        result = subprocess.run([sys.executable, '-c', wrapper, str(bundle / 'omarchy'),
                                 str(bundle / 'omarchy/install-release.py'), '--bundle', str(bundle)],
                                env=env, capture_output=True, text=True)
        expected = 0 if scenario == 'ready' else 2 if scenario == 'input-blocked' else 1
        assert result.returncode == expected, (scenario, result.stdout, result.stderr)
        assert trust.read_bytes() == b'preserve paired identity', scenario
        if scenario in ('active', 'denied'):
            assert target.read_text() == 'original host', scenario
        if scenario == 'active':
            assert 'sudo' not in log.read_text()
        if scenario == 'input-blocked':
            assert 'Keyboard and mouse control need permission' in result.stdout
            assert 'Open Lumina in the bar to share and pair' not in result.stdout
        if scenario in ('ready', 'input-blocked'):
            assert target.read_bytes() == binary.read_bytes()
            assert (home / '.local/share/lumina-updater/current').is_symlink()
print('Release installation passed: active host, denied setup, readiness and paired identity preservation.')
