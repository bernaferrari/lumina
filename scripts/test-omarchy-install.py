#!/usr/bin/env python3
"""Installer safety: truncated downloads, root refusal, ref pinning and package installs.

Everything runs against a temporary home with Git, pacman, sudo and the service
manager faked; nothing is downloaded or installed on this computer.
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

REPO = Path(__file__).resolve().parents[1]
INSTALLERS = [REPO / 'omarchy/install.sh', REPO / 'omarchy/install-source.sh']
COMMIT = '0123456789abcdef0123456789abcdef01234567'


def write(path, text, mode=0o755):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    path.chmod(mode)


with tempfile.TemporaryDirectory(prefix='lumina-install-test-') as directory:
    root = Path(directory)
    log = root / 'commands.log'

    # 1. A download cut short anywhere (curl | bash) runs nothing.
    tripwires = root / 'tripwires'
    for name in ('python3', 'openssl', 'curl', 'git', 'sudo', 'pacman', 'cargo', 'omarchy', 'hyprctl',
                 'mktemp', 'id', 'pkg-config', 'ln', 'mkdir'):
        write(tripwires / name, f'#!/bin/sh\necho "{name} $*" >> "$TEST_LOG"\n')
    env = dict(os.environ, HOME=str(root / 'truncated-home'), TEST_LOG=str(log),
               PATH=f'{tripwires}:/usr/bin:/bin', LUMINA_INSTALL_FROM_SOURCE='0')
    for installer in INSTALLERS:
        data = installer.read_bytes()
        cuts = {len(b''.join(data.splitlines(keepends=True)[:n])) for n in range(len(data.splitlines()))}
        cuts.update(range(max(0, len(data) - 16), len(data)))
        for cut in sorted(cuts):
            if data[:cut].rstrip() in (data.rstrip(), data.rstrip()[:-len(' "$@"')]):
                continue  # The whole script arrived (at most the unused "$@" is missing).
            log.write_text('')
            subprocess.run(['bash'], input=data[:cut], env=env, capture_output=True, timeout=20)
            assert log.read_text() == '', f'{installer.name} truncated at byte {cut} ran: {log.read_text()}'
        assert data.rstrip().endswith(b'\nmain "$@"'), f'{installer.name} must call main on its last line'

    # 2. Root is refused before anything happens.
    for installer in INSTALLERS:
        text = installer.read_text()
        assert text.count('${EUID:-$(id -u)} -eq 0') == 1 and '\nmain() {\n  refuse_root\n' in text, installer.name
        as_root = root / ('root-' + installer.name)
        as_root.write_text(text.replace('${EUID:-$(id -u)}', '${TEST_EUID}'))
        for source in ('0', '1'):
            log.write_text('')
            result = subprocess.run(['bash', str(as_root)], env=dict(env, TEST_EUID='0', LUMINA_INSTALL_FROM_SOURCE=source),
                                    capture_output=True, text=True)
            assert result.returncode == 1 and 'desktop user, not as root' in result.stderr, result.stderr
            assert log.read_text() == '', log.read_text()

    # 3. Source installs: ref resolution, re-runs that switch refs, and package installs.
    template = root / 'template'
    shutil.copytree(REPO / 'omarchy', template / 'omarchy', ignore=shutil.ignore_patterns('__pycache__'))
    shutil.copytree(REPO / 'distribution', template / 'distribution')
    write(template / 'rust/target/release/lumina-host-agent', '''#!/usr/bin/env python3
import json, sys
if sys.argv[1:3] == ['doctor', '--json']:
    print(json.dumps({'schema_version': 1, 'checks': [{'id': 'uinput_access', 'status': 'present'}]}))
    sys.exit(0)
print('{"running":false,"port":4435}')
''')
    commands = root / 'commands'
    write(commands / 'git', '''#!/usr/bin/env python3
import os, pathlib, shutil, sys
args = sys.argv[1:]
with open(os.environ["TEST_LOG"], "a") as log: log.write("git " + " ".join(args) + "\\n")
where = pathlib.Path(".")
while args and args[0] in ("-C", "-c"):
    if args[0] == "-C": where = pathlib.Path(args[1])
    args = args[2:]
if args[0] == "ls-remote":
    print(os.environ.get("TAGS", "").replace(";", "\\n"))
elif args[0] == "init":
    (where / ".git").mkdir(parents=True, exist_ok=True)
elif args[:2] == ["remote", "set-url"]:
    if not (where / ".git/origin").exists(): sys.exit(2)
    (where / ".git/origin").write_text(args[3])
elif args[:2] == ["remote", "add"]:
    (where / ".git/origin").write_text(args[3])
elif args[0] == "fetch":
    if args[-1] in os.environ.get("FAIL_FETCH", "").split(): sys.exit(128)
    (where / ".git/FETCH_HEAD").write_text(args[-1])
elif args[0] == "checkout":
    assert args[-1] == "FETCH_HEAD"
    shutil.copytree(os.environ["TEMPLATE"], where, dirs_exist_ok=True)
''')
    write(commands / 'pacman', '''#!/bin/bash
printf 'pacman %s\\n' "$*" >> "$TEST_LOG"
if [[ "$1" == -T ]]; then [[ -z "${MISSING:-}" ]] && exit 0; printf '%s\\n' $MISSING; exit 127; fi
if [[ -n "${PACMAN_ERROR:-}" ]]; then printf '%s\\n' "$PACMAN_ERROR" >&2; exit 1; fi
''')
    write(commands / 'sudo', '#!/bin/bash\nprintf "sudo %s\\n" "$*" >> "$TEST_LOG"\n'
                             'if [[ -x "$FAKE_BIN/$1" ]]; then exec "$FAKE_BIN/$1" "${@:2}"; fi\n')
    write(commands / 'systemctl', '#!/bin/bash\nprintf "systemctl %s\\n" "$*" >> "$TEST_LOG"\n[[ "$*" != *is-active* ]]\n')
    for name in ('omarchy', 'omarchy-shell', 'cargo', 'ufw'):
        write(commands / name, f'#!/bin/bash\nprintf "{name} %s\\n" "$*" >> "$TEST_LOG"\n'
                               f'[[ "{name} $*" != "${{TEST_FAIL:-}}" ]]\n')

    home = root / 'home'
    source = home / '.local/share/lumina/src'
    base = dict(os.environ, HOME=str(home), TEST_LOG=str(log), FAKE_BIN=str(commands), TEMPLATE=str(template),
                PATH=f'{commands}:{os.environ["PATH"]}', LUMINA_INSTALL_FROM_SOURCE='1',
                PYTHONDONTWRITEBYTECODE='1')
    for name in ('LUMINA_REF', 'LUMINA_BRANCH', 'LUMINA_SRC', 'LUMINA_REPO', 'XDG_CONFIG_HOME', 'XDG_CACHE_HOME'):
        base.pop(name, None)

    def install(expect=0, via='install.sh', **extra):
        log.write_text('')
        result = subprocess.run(['bash', str(REPO / 'omarchy' / via)], env=dict(base, **extra),
                                capture_output=True, text=True, stdin=subprocess.DEVNULL)
        assert result.returncode == expect, f'{extra}: {result.stdout}\n{result.stderr}'
        calls = log.read_text()
        assert not any(flag in calls for flag in ('pacman -Sy', 'pacman -Syu', 'pacman -Su')), calls
        return result, calls

    def fetched(calls):
        return [line.split()[-1] for line in calls.splitlines() if ' fetch --depth 1 origin ' in line]

    write(template / 'rust/Cargo.toml', '')
    write(template / 'app/omarchy/sdk.sh', '#!/bin/bash\nexit 0\n')
    write(template / 'app/omarchy/Cargo.toml', '')
    write(template / 'app/omarchy/target/release/lumina-omarchy-desktop', 'desktop')
    write(template / 'app/omarchy/lumina-omarchy-desktop.desktop', 'launcher')
    write(template / 'assets/icon.svg', 'icon')
    base['XDG_DATA_HOME'] = str(home / '.local/share')
    result = subprocess.run(['bash', str(template / 'omarchy/install-source.sh'), '--from-checkout'],
                            env=base, capture_output=True, text=True)
    assert result.returncode == 0, result.stderr
    assert not fetched(log.read_text())
    assert (home / '.local/bin/lumina-omarchy-desktop').read_text() == 'desktop'
    assert (home / '.local/share/applications/lumina-omarchy-desktop.desktop').read_text() == 'launcher'
    assert (home / '.local/share/icons/hicolor/scalable/apps/lumina-omarchy-desktop.svg').read_text() == 'icon'
    assert f'--manifest-path {template.resolve()}/app/omarchy/Cargo.toml' in log.read_text()
    assert f'--manifest-path {template.resolve()}/rust/Cargo.toml' in log.read_text()

    tags = ';'.join(f'{"0" * 40}\trefs/tags/{tag}' for tag in ('v0.9.0', 'v0.10.0', 'v0.2.0', 'v1.0.0-rc1', 'nightly'))
    _, calls = install(TAGS=tags)
    assert fetched(calls) == ['v0.10.0'], calls
    assert f'git -C {source} -c init.defaultBranch=main init -q' in calls
    assert f'git -C {source} checkout -q --force --detach FETCH_HEAD' in calls
    assert 'sudo pacman' not in calls, 'nothing missing means no administrator prompt'
    assert (home / '.local/bin/lumina-host-agent').exists()

    write(root / 'shell/shell.qml', 'function reloadPlugins() {}')
    _, calls = install(TAGS=tags, OMARCHY_PATH=str(root))
    assert 'omarchy-shell shell reloadPlugins' in calls
    base['OMARCHY_PATH'] = str(root / 'older-shell')
    for failure, detail in (('omarchy-shell shell rescanPlugins', 'could not refresh Omarchy plugins'),
                            ('omarchy bar put lumina --before omarchy.tailscale', 'could not place Lumina on the bar'),
                            ('ufw reload', 'UFW setup is incomplete')):
        result, _ = install(expect=1, TAGS=tags, TEST_FAIL=failure)
        assert detail in result.stderr and 'The sharing host is installed.' in result.stderr
        assert 'Lumina is in your bar' not in result.stdout
        assert (home / '.local/bin/lumina-host-agent').is_file()
        install(TAGS=tags)

    # Bar and menu installs use the same XDG directory as the host/updater.
    custom_config = root / 'custom-config'
    custom_menu = custom_config / 'omarchy/extensions/omarchy-menu.jsonc'
    write(custom_menu, '{"custom.editor":{"label":"Editor"}}', 0o600)
    default_menu = home / '.config/omarchy/extensions/omarchy-menu.jsonc'
    default_before = default_menu.read_bytes()
    _, calls = install(XDG_CONFIG_HOME=str(custom_config), TAGS=tags)
    assert 'setup.lumina' in custom_menu.read_text() and 'custom.editor' in custom_menu.read_text()
    assert (custom_config / 'omarchy/plugins/lumina/manifest.json').is_file()
    assert default_menu.read_bytes() == default_before, 'custom XDG install must not rewrite the default menu'

    # Re-runs reuse the shallow clone and fetch whatever is requested now.
    for extra, expected in (({'LUMINA_BRANCH': 'feature/x'}, 'feature/x'), ({'LUMINA_REF': COMMIT}, COMMIT),
                            ({'LUMINA_REF': 'v0.9.0', 'LUMINA_BRANCH': 'ignored'}, 'v0.9.0'), ({}, 'main')):
        _, calls = install(**extra)
        assert fetched(calls) == [expected], (extra, calls)
        assert ' init ' not in calls and 'checkout -q --force --detach FETCH_HEAD' in calls
        assert (source / '.git/FETCH_HEAD').read_text() == expected
    _, calls = install(via='install-source.sh', LUMINA_REPO='https://example.invalid/fork.git', TAGS=tags)
    assert fetched(calls) == ['v0.10.0'] and (source / '.git/origin').read_text() == 'https://example.invalid/fork.git'

    result, calls = install(expect=1, LUMINA_REF='--upload-pack=touch')
    assert 'not a valid Git' in result.stderr and not fetched(calls)
    result, calls = install(expect=1, LUMINA_REF='0123abc', FAIL_FETCH='0123abc')
    assert 'full 40-character commit' in result.stderr and 'cargo' not in calls

    # Only missing packages are installed, without a partial database refresh.
    _, calls = install(MISSING='clang nasm')
    assert 'sudo pacman -S --needed --noconfirm clang nasm' in calls, calls
    for error in ('error: target not found: nasm', "error: failed retrieving file 'nasm-2.16.pkg.tar.zst' from mirror : The requested URL returned error: 404"):
        result, calls = install(expect=1, MISSING='nasm', PACMAN_ERROR=error)
        assert 'sudo pacman -Syu' in result.stderr and 'out of date' in result.stderr, result.stderr
        assert 'cargo' not in calls and fetched(calls) == []
    result, calls = install(expect=1, MISSING='nasm', PACMAN_ERROR='error: failed to init transaction (unable to lock database)')
    assert 'pacman -Syu' not in result.stderr and 'installing build packages failed' in result.stderr

    # A folder that is not a checkout is never overwritten.
    stranger = root / 'not-a-checkout'
    write(stranger / 'notes.txt', 'mine', 0o644)
    result, calls = install(expect=1, LUMINA_SRC=str(stranger))
    assert 'is not a Lumina checkout' in result.stderr and (stranger / 'notes.txt').read_text() == 'mine'
    assert ' init ' not in calls

print('Omarchy installer passed: truncated downloads, root refusal, ref pinning and re-runs, and full-upgrade guidance.')
