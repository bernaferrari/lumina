#!/usr/bin/env python3
"""Test developer installer outcomes and explicit input setup without touching the host."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

REPO = Path(__file__).resolve().parents[1]
reports = {
    'input-blocked': (1, {'schema_version': 1, 'checks': [{'id': 'uinput_access', 'status': 'blocked'}]}),
    'capture-blocked': (1, {'schema_version': 1, 'checks': [{'id': 'wayland_session', 'status': 'blocked', 'detail': 'Run inside the desktop session.'}]}),
    'present': (0, {'schema_version': 1, 'checks': [{'id': 'uinput_access', 'status': 'present'}, {'id': 'capture_backend', 'status': 'unverified'}]}),
    'invalid-report': (1, {'bad': True}),
    'unexpected-exit': (1, {'schema_version': 1, 'checks': [{'id': 'uinput_access', 'status': 'present'}]}),
}

with tempfile.TemporaryDirectory(prefix='lumina-readiness-test-') as directory:
    home = Path(directory)
    commands = home / 'commands'
    commands.mkdir()
    log = home / 'commands.log'
    for command in ('omarchy', 'omarchy-shell', 'cargo', 'git', 'ufw', 'pacman', 'systemctl'):
        stub = commands / command
        stub.write_text('#!/bin/bash\nprintf "%s\\n" "' + command + ' $*" >> "$TEST_LOG"\n[[ "$*" != *is-active* ]]\n')
        stub.chmod(0o755)
    sudo = commands / 'sudo'
    sudo.write_text('#!/bin/bash\nprintf "%s\\n" "sudo $*" >> "$TEST_LOG"\n[[ "${DENY_SUDO:-0}" == 0 ]]\n')
    sudo.chmod(0o755)
    source = home / 'source'
    shutil.copytree(REPO / 'omarchy', source / 'omarchy', ignore=shutil.ignore_patterns('__pycache__'))
    shutil.copytree(REPO / 'distribution', source / 'distribution')
    (source / '.git').mkdir()
    binary = source / 'rust/target/release/lumina-host-agent'
    binary.parent.mkdir(parents=True)
    binary.write_text('''#!/usr/bin/env python3
import os, sys
if sys.argv[1:3] == ['doctor', '--json']:
 print(os.environ['DOCTOR_REPORT'])
 sys.exit(int(os.environ['DOCTOR_EXIT']))
print('{"running":false,"port":4435}')
''')
    binary.chmod(0o755)
    env = dict(os.environ, HOME=str(home), LUMINA_HOST_ONLY='1', LUMINA_SRC=str(source), LUMINA_INSTALL_FROM_SOURCE="1", TEST_LOG=str(log), PATH=f'{commands}:{os.environ["PATH"]}', PYTHONDONTWRITEBYTECODE='1')
    for name, (exit_code, report) in reports.items():
        current = dict(env, DOCTOR_REPORT=json.dumps(report), DOCTOR_EXIT=str(exit_code))
        result = subprocess.run(['bash', str(REPO / 'omarchy/install.sh')], env=current, capture_output=True, text=True)
        expected = 0 if name == 'present' else 2
        assert result.returncode == expected, f'{name}: {result.stdout}\n{result.stderr}'
        if name == 'input-blocked':
            assert 'Keyboard and mouse control need permission' in result.stdout, result.stdout + result.stderr
            assert 'lumina-omarchy setup-input' in result.stdout
            assert 'log out and back in' in result.stdout.lower()
        if expected != 0:
            assert 'Click Lumina in the bar to share and pair' not in result.stdout
        else:
            assert 'Check the screen, keyboard and mouse in your first remote session' in result.stdout
        assert 'usermod' not in log.read_text(), 'normal install must not silently change input permissions'
        checked = subprocess.run(['bash', str(home / '.local/bin/lumina-omarchy'), 'check'], env=current, capture_output=True, text=True)
        assert checked.returncode == expected, f'installed check: {checked.stdout}\n{checked.stderr}'
    # The explicit setup command is exercised with all privileged commands stubbed.
    uname = commands / 'uname'
    uname.write_text('#!/bin/bash\nprintf "Linux\\n"\n')
    uname.chmod(0o755)
    log.write_text('')
    result = subprocess.run(['bash', str(home / '.local/bin/lumina-omarchy'), 'setup-input'], env=env, capture_output=True, text=True)
    assert result.returncode == 0, result.stderr
    calls = log.read_text()
    assert 'groupadd --system --force lumina-input' in calls
    assert 'usermod -aG lumina-input' in calls
    assert 'tee /etc/udev/rules.d/70-lumina-uinput.rules' in calls
    assert 'tee /etc/modules-load.d/lumina-uinput.conf' in calls
    assert 'chmod 666' not in calls and 'usermod -aG input ' not in calls
    assert 'Log out and back in' in result.stdout
    log.write_text('')
    denied = subprocess.run(['bash', str(home / '.local/bin/lumina-omarchy'), 'setup-input'], env=dict(env, DENY_SUDO='1'), capture_output=True, text=True)
    assert denied.returncode != 0
    assert log.read_text().strip() == 'sudo -v', 'denied approval must not proceed with setup'
print('Omarchy readiness regressions passed: five installer/check outcomes, explicit virtual-input setup, and denied approval.')
