#!/usr/bin/env python3
"""Uninstall Lumina from a disposable home with every privileged/service command faked."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

REPO = Path(__file__).resolve().parents[1]
UNITS = ('lumina-update.timer', 'lumina-update.service', 'lumina-sharing.service', 'lumina-host-agent.service')
# Real system files can only matter on a Linux machine that already has Lumina's
# input permission; privileged commands are still faked there.
HOST_HAS_INPUT_FILES = any(Path(p).exists() for p in ('/etc/udev/rules.d/70-lumina-uinput.rules',
                                                       '/etc/modules-load.d/lumina-uinput.conf'))


def write(path, text, mode=0o755):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    path.chmod(mode)


def fake_commands(commands):
    log = '>> "$TEST_LOG"'
    write(commands / 'systemctl', '''#!/usr/bin/env python3
import json, os, pathlib, sys
args = sys.argv[1:]
with open(os.environ["TEST_LOG"], "a") as log: log.write("systemctl " + " ".join(args) + "\\n")
path = pathlib.Path(os.environ["UNIT_STATE"])
state = json.loads(path.read_text()) if path.exists() else {}
args = [a for a in args if a != "--user"]
action, units = args[0], [a for a in args[1:] if not a.startswith("-")]
for unit in units:
    entry = state.setdefault(unit, {"enabled": False, "active": False})
    if action == "is-active": sys.exit(0 if entry["active"] else 3)
    if action == "enable": entry["enabled"] = True; entry["active"] = entry["active"] or "--now" in args
    if action == "disable": entry["enabled"] = False; entry["active"] = entry["active"] and "--now" not in args
    if action == "stop": entry["active"] = False
path.write_text(json.dumps(state))
''')
    # Only fake commands are ever executed through sudo; anything else (rm on /etc) is just logged.
    write(commands / 'sudo', f'''#!/bin/bash
printf 'sudo %s\\n' "$*" {log}
if [[ "$1" == -v ]]; then [[ "${{DENY_SUDO:-0}}" == 0 ]]; exit; fi
[[ "${{DENY_SUDO:-0}}" == 0 ]] || exit 1
if [[ -x "$FAKE_BIN/$1" ]]; then exec "$FAKE_BIN/$1" "${{@:2}}"; fi
exit 0
''')
    write(commands / 'getent', '#!/bin/bash\n[[ "$1 $2" == "group lumina-input" && -f "$GROUP_STATE" ]] || exit 2\necho "lumina-input:x:950:tester"\n')
    write(commands / 'groupdel', f'#!/bin/bash\nprintf "groupdel %s\\n" "$*" {log}\nrm -f "$GROUP_STATE"\n')
    for name in ('gpasswd', 'udevadm', 'omarchy-shell'):
        write(commands / name, f'#!/bin/bash\nprintf "{name} %s\\n" "$*" {log}\n')
    write(commands / 'omarchy', f'#!/bin/bash\nprintf "omarchy %s\\n" "$*" {log}\n')
    write(commands / 'ufw', f'''#!/bin/bash
printf 'ufw %s\\n' "$*" {log}
if [[ "$1 $2" == "status numbered" ]]; then
  printf '[ 1] 4435/udp ALLOW IN 10.0.0.0/8 # lumina\\n[ 2] 22/tcp ALLOW IN Anywhere # ssh\\n[ 3] 5353/udp ALLOW IN 10.0.0.0/8 # lumina\\n'
fi
''')


def install(home, env):
    """Reproduce what the installers leave behind, using the real scripts where possible."""
    agent = home / '.local/bin/lumina-host-agent'
    write(agent, '''#!/bin/bash
case "$1 $2" in
  "share status") [[ -f "$SHARING_STATE" ]] && echo '{"running":true,"port":4435}' || echo '{"running":false,"port":4435}' ;;
  "share stop") printf 'agent share stop\\n' >> "$TEST_LOG"; rm -f "$SHARING_STATE" ;;
esac
''')
    subprocess.run(['bash', str(REPO / 'omarchy/bin/lumina-omarchy'), 'install'], env=env, check=True,
                   capture_output=True, stdin=subprocess.DEVNULL)
    # The signed updater: release copy, lumina-update, manager symlink, plugin link and timer.
    subprocess.run([sys.executable, str(REPO / 'omarchy/install-updater.py'), '--source', str(REPO / 'omarchy')],
                   env=env, check=True, capture_output=True)
    config = home / '.config'
    units = config / 'systemd/user'
    write(units / 'lumina-sharing.service', '[Service]\nExecStart=lumina-host-agent\n', 0o644)
    write(units / 'lumina-host-agent.service', '[Service]\nExecStart=lumina-host-agent\n', 0o644)
    (units / 'timers.target.wants').mkdir(exist_ok=True)
    wants = units / 'timers.target.wants/lumina-update.timer'
    wants.unlink(missing_ok=True)
    wants.symlink_to(units / 'lumina-update.timer')
    state = json.loads(Path(env['UNIT_STATE']).read_text())
    state['lumina-sharing.service'] = {'enabled': False, 'active': True}
    Path(env['UNIT_STATE']).write_text(json.dumps(state))
    Path(env['SHARING_STATE']).touch()
    Path(env['GROUP_STATE']).touch()
    write(home / '.local/bin/lumina-omarchy-desktop', 'manager')
    write(home / '.local/share/applications/lumina-omarchy-desktop.desktop', 'launcher')
    write(home / '.local/share/icons/hicolor/scalable/apps/lumina-omarchy-desktop.svg', 'icon')
    write(home / '.local/bin/lumina-host-agent.previous', 'old host')
    write(home / '.local/share/lumina/src/.git/HEAD', 'ref: main\n', 0o644)
    write(home / '.cache/lumina/updates/state.json', '{}', 0o600)
    write(config / 'lumina/sharing/identity/device-trust.json', '{"device":"fixture"}', 0o600)
    write(config / 'lumina/sharing/config.json', '{"port":4435}', 0o600)
    write(config / 'lumina/updates.json', '{"automatic":true}', 0o600)
    write(config / 'lumina/update.lock', '', 0o600)
    write(home / '.lumina/incoming/photo.jpg', 'received file', 0o644)


def lumina_paths(home):
    config = home / '.config'
    return [home / '.local/bin' / name for name in
            ('lumina-host-agent', 'lumina-host-agent.previous', 'lumina-update', 'lumina-omarchy')] + [
        home / '.local/bin/lumina-omarchy-desktop',
        home / '.local/share/applications/lumina-omarchy-desktop.desktop',
        home / '.local/share/icons/hicolor/scalable/apps/lumina-omarchy-desktop.svg',
        home / '.local/share/lumina-updater', home / '.local/share/lumina-omarchy', home / '.local/share/lumina',
        home / '.cache/lumina', config / 'omarchy/plugins/lumina', config / 'systemd/user/timers.target.wants/lumina-update.timer',
    ] + [config / 'systemd/user' / unit for unit in UNITS]


def exists(path):
    return path.exists() or path.is_symlink()


def remove(env, *args, stdin=None):
    return subprocess.run(['bash', str(Path(env['HOME']) / '.local/bin/lumina-omarchy'), 'remove', *args],
                          env=env, input=stdin, stdin=None if stdin is not None else subprocess.DEVNULL,
                          capture_output=True, text=True)


with tempfile.TemporaryDirectory(prefix='lumina-remove-test-') as directory:
    root = Path(directory)
    commands = root / 'commands'
    fake_commands(commands)
    log = root / 'commands.log'

    def scenario(name):
        home = root / name / "Home's space"
        (home / '.config/omarchy/extensions').mkdir(parents=True)
        (home / '.config/omarchy/plugins').mkdir(parents=True)
        (home / '.config/omarchy/extensions/omarchy-menu.jsonc').write_text('{"custom.editor": {"label": "Editor"}}\n')
        write(home / '.local/bin/unrelated', 'keep me')
        write(home / '.config/systemd/user/unrelated.service', '[Service]\n', 0o644)
        env = dict(os.environ, HOME=str(home), XDG_CONFIG_HOME=str(home / '.config'), XDG_CACHE_HOME=str(home / '.cache'),
                   PATH=f'{commands}:{os.environ["PATH"]}', FAKE_BIN=str(commands), TEST_LOG=str(log),
                   UNIT_STATE=str(root / name / 'units.json'), SHARING_STATE=str(root / name / 'sharing'),
                   GROUP_STATE=str(root / name / 'group'), PYTHONDONTWRITEBYTECODE='1')
        env['XDG_DATA_HOME'] = str(home / '.local/share')
        env.pop('LUMINA_AGENT', None)
        env.pop('LUMINA_ASSUME_YES', None)
        install(home, env)
        assert all(exists(path) for path in lumina_paths(home)), [p for p in lumina_paths(home) if not exists(p)]
        log.write_text('')
        return home, env

    def assert_removed(home, env):
        left = [str(path) for path in lumina_paths(home) if exists(path)]
        assert not left, f'left behind: {left}'
        assert (home / '.local/bin/unrelated').read_text() == 'keep me'
        assert (home / '.config/systemd/user/unrelated.service').exists()
        assert (home / '.lumina/incoming/photo.jpg').exists(), 'received files are not Lumina installation state'
        assert 'lumina' not in (home / '.config/omarchy/extensions/omarchy-menu.jsonc').read_text()
        state = json.loads(Path(env['UNIT_STATE']).read_text())
        for unit in UNITS:
            assert not state.get(unit, {}).get('enabled') and not state.get(unit, {}).get('active'), (unit, state)
        assert not Path(env['SHARING_STATE']).exists(), 'sharing must be stopped'

    # Full removal, non-interactive.
    home, env = scenario('full')
    result = remove(env, '--yes')
    assert result.returncode == 0, result.stdout + result.stderr
    assert_removed(home, env)
    assert not (home / '.config/lumina').exists(), 'default removal forgets identity and pairings'
    assert 'Every device will have to pair again' in result.stdout
    assert 'including this computer\'s identity and paired devices' in result.stdout
    calls = log.read_text()
    assert 'systemctl --user disable --now lumina-update.timer' in calls, 'the 2-minute updater must stop'
    assert 'systemctl --user daemon-reload' in calls
    assert 'agent share stop' in calls
    assert 'sudo ufw --force delete 3' in calls and 'sudo ufw --force delete 1' in calls
    assert 'delete 2' not in calls, 'untagged firewall rules are kept'
    assert 'sudo rm -f /etc/udev/rules.d/70-lumina-uinput.rules' in calls or HOST_HAS_INPUT_FILES
    assert 'sudo rm -f /etc/modules-load.d/lumina-uinput.conf' in calls
    assert 'gpasswd -d' in calls and 'groupdel lumina-input' in calls
    assert 'udevadm trigger --subsystem-match=misc --sysname-match=uinput' in calls
    assert not Path(env['GROUP_STATE']).exists()

    # Running it again (lumina-omarchy itself is gone, so from a checkout) succeeds and has nothing left to do for input permission.
    log.write_text('')
    again = subprocess.run(['bash', str(REPO / 'omarchy/bin/lumina-omarchy'), 'remove', '--yes'], env=env,
                           capture_output=True, text=True, stdin=subprocess.DEVNULL)
    assert again.returncode == 0, again.stdout + again.stderr
    assert_removed(home, env)
    if not HOST_HAS_INPUT_FILES:
        assert 'groupdel' not in log.read_text() and 'virtual keyboard/mouse access' not in again.stdout

    # --keep-pairings keeps identity and trust, and removes everything else.
    home, env = scenario('keep')
    result = remove(env, '--yes', '--keep-pairings')
    assert result.returncode == 0, result.stdout + result.stderr
    assert_removed(home, env)
    config = home / '.config/lumina'
    assert (config / 'sharing/identity/device-trust.json').read_text() == '{"device":"fixture"}'
    assert (config / 'sharing/config.json').exists()
    assert not (config / 'updates.json').exists() and not (config / 'update.lock').exists()
    assert f'in {config}/sharing;' in result.stdout
    assert 'Every device will have to pair again' not in result.stdout
    again = subprocess.run(['bash', str(REPO / 'omarchy/bin/lumina-omarchy'), 'remove', '--yes', '--keep-pairings'],
                           env=env, capture_output=True, text=True, stdin=subprocess.DEVNULL)
    assert again.returncode == 0 and (config / 'sharing/identity/device-trust.json').exists(), again.stderr

    # Declining the administrator step removes the user's copy only and never calls sudo.
    home, env = scenario('declined')
    result = remove(env, stdin='y\nn\n')
    assert result.returncode == 0, result.stdout + result.stderr
    assert_removed(home, env)
    assert 'sudo' not in log.read_text(), log.read_text()
    assert Path(env['GROUP_STATE']).exists()
    assert 'sudo groupdel lumina-input' in result.stdout and 'sudo ufw status numbered' in result.stdout

    # Refused administrator approval is reported and skipped the same way.
    home, env = scenario('denied')
    result = remove(dict(env, DENY_SUDO='1'), '--yes')
    assert result.returncode == 0, result.stdout + result.stderr
    assert_removed(home, env)
    assert [line for line in log.read_text().splitlines() if line.startswith('sudo')] == ['sudo -v'], log.read_text()
    assert 'Administrator approval was not granted' in result.stdout

    # Declining (or no answer at all) removes nothing.
    home, env = scenario('cancelled')
    for answer in ('n\n', None):
        result = remove(env, stdin=answer)
        assert result.returncode == 1 and 'Nothing was removed' in result.stdout, result.stdout + result.stderr
        assert all(exists(path) for path in lumina_paths(home))
        assert (home / '.config/lumina/sharing/identity/device-trust.json').exists()
    assert 'sudo' not in log.read_text() and 'disable' not in log.read_text()
    assert remove(env, '--bogus').returncode == 1

print('Omarchy removal passed: full uninstall, repeat removal, kept pairings, updater timer, declined/denied sudo, and cancel.')
