#!/usr/bin/env python3
"""Exercise the actual bar installer in an isolated home, never the user's menu."""
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile

REPO = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('menu_editor', REPO / 'omarchy/edit-menu.py')
editor = importlib.util.module_from_spec(spec)
spec.loader.exec_module(editor)
fixtures = {
    'empty-file': '',
    'empty-object': '{\n}\n',
    'one-line-empty': '{}\n',
    'custom-no-comma': '{\n  "custom.editor": {"label": "Editor"}\n}\n',
    'one-line': '{"custom.editor": {"label":"Editor"}}\n',
    'comments-nested': '// customized menu\n{\n  /* keep block */ "custom.editor": {"label": "// } \\\"quoted\\\"", "children": [{"test":true},]}, // keep tail\n}\n',
    'trailing-comment': '{"custom.editor": {"label":"Editor"}} // end comment\n',
    'inline-comment': '{"custom.editor": /* keep */ {"label":"Editor"} /* before close */}\n',
    'string-marker': '{"custom.editor": {"label":"// lumina:begin and // lumina:end"}}\n',
}
invalid = ['{', '{"x":1 "y":2}', '{"x":1 2}', '{"x":1,"x":2}', '[1,2]', '{/* open', '{"x": NaN}']


def run(args, env, success=True):
    result = subprocess.run(args, env=env, capture_output=True, text=True, stdin=subprocess.DEVNULL)
    assert (result.returncode == 0) == success, f'{args}: {result.stdout}\n{result.stderr}'
    return result


with tempfile.TemporaryDirectory(prefix='lumina-menu-test-') as directory:
    home = Path(directory)
    commands = home / 'commands'
    commands.mkdir()
    for command in ('omarchy-shell', 'ufw', 'sudo'):
        stub = commands / command
        stub.write_text('#!/bin/bash\nexit 0\n')
        stub.chmod(0o755)
    # A temporary HOME alone still reaches the logged-in desktop's user manager.
    systemctl = commands / 'systemctl'
    systemctl.write_text('#!/bin/bash\necho "$*" >> "$HOME/user-unit-calls"\n')
    systemctl.chmod(0o755)
    omarchy = commands / 'omarchy'
    omarchy.write_text('#!/bin/bash\nif [[ "$1 $2" == "menu refresh" && "${FAIL_MENU_REFRESH:-0}" == 1 ]]; then exit 1; fi\nexit 0\n')
    omarchy.chmod(0o755)
    agent = commands / 'lumina-host-agent'
    agent.write_text('#!/bin/bash\nprintf \'{"running":false,"port":4435}\\n\'\n')
    agent.chmod(0o755)
    menu = home / '.config/omarchy/extensions/omarchy-menu.jsonc'
    menu.parent.mkdir(parents=True)
    runtime = home / 'runtime'
    runtime.mkdir(mode=0o700)
    env = dict(HOME=str(home), PATH=f'{commands}:{os.environ["PATH"]}', PYTHONDONTWRITEBYTECODE='1',
               XDG_RUNTIME_DIR=str(runtime), DBUS_SESSION_BUS_ADDRESS=f'unix:path={runtime}/bus',
               LANG='C.UTF-8', USER='lumina-test')
    source_install = ['bash', str(REPO / 'omarchy/bin/lumina-omarchy'), 'install']
    installed = ['bash', str(home / '.local/bin/lumina-omarchy')]
    # A user may toggle or request a pairing while the service is still starting.
    slow = commands / 'delayed-agent'
    slow.write_text("""#!/bin/bash
echo "$*" >> "$HOME/actions"
case "$2" in
  status)
    if (( $(grep -c 'share status' "$HOME/actions") >= 3 )) && [[ -z "$NEVER_READY" ]]; then
      echo '{"serviceActive":true,"running":true}'
    else
      echo '{"serviceActive":true,"running":false}'
    fi ;;
  pair) echo 'test-only' ;;
esac
""")
    slow.chmod(0o755)
    for tool in ('wl-copy', 'qrencode', 'sleep', 'clear'):
        stub = commands / tool
        stub.write_text('#!/bin/bash\nexit 0\n')
        stub.chmod(0o755)
    delayed = dict(env, LUMINA_AGENT=str(slow))
    log = home / 'actions'
    run(source_install[:-1] + ['toggle'], delayed)
    assert log.read_text().splitlines() == ['share status', 'share stop']
    log.write_text('')
    run(source_install[:-1] + ['pair'], delayed)
    assert log.read_text().splitlines() == ['share status'] * 3 + ['share pair --plain']
    log.write_text('')
    run(source_install[:-1] + ['pair'], dict(delayed, NEVER_READY='1'), success=False)
    assert 'share pair' not in log.read_text()
    discovery = commands / 'discovery-agent'
    discovery.write_text("""#!/bin/bash
echo "$*" >> "$HOME/actions"
case "$2" in
  status) echo "$STATUS" ;;
  nearby) exit "${NEARBY_RESULT:-0}" ;;
esac
""")
    discovery.chmod(0o755)
    for state, code, expected in [
        ('{"running":false}', 0, ['share status', 'share nearby on']),
        ('{"running":true}', 1, ['share status', 'share stop', 'share nearby on', 'share start']),
        ('{"running":true,"viewers":1}', 1, ['share status']),
        ('{"running":true,"askingCount":1}', 1, ['share status']),
    ]:
        log.write_text('')
        run(source_install[:-1] + ['nearby', 'on'],
            dict(env, LUMINA_AGENT=str(discovery), STATUS=state, NEARBY_RESULT=str(code)), success=code == 0)
        assert log.read_text().splitlines() == expected
    for name, original in fixtures.items():
        menu.write_text(original)
        menu.chmod(0o640)
        expected = editor.parse(original)[0] if original.strip() else {}
        run(source_install, env)
        once = menu.read_bytes()
        parsed = editor.parse(once.decode())[0]
        assert 'setup.lumina' in parsed, name
        assert all(parsed[key] == value for key, value in expected.items()), name
        assert menu.stat().st_mode & 0o777 == 0o640, name
        run(installed + ['install'], env)
        assert menu.read_bytes() == once, f'{name}: reinstallation must be idempotent'
        removed = run(installed + ['remove', '--yes', '--keep-pairings'], env)
        assert '--user disable --now lumina-sharing.service' in (home / 'user-unit-calls').read_text().splitlines()
        assert f'in {home}/.config/lumina/sharing;' in removed.stdout, 'removal must identify the retained pairing directory'
        assert editor.parse(menu.read_text())[0] == expected, name
        if original.strip():
            assert menu.read_text() == original, f'{name}: customized source/comments changed'
        assert not list(menu.parent.glob('.lumina-menu-backup-*')), name
    for original in invalid:
        menu.write_text(original)
        run(source_install, env, success=False)
        assert menu.read_text() == original, 'invalid original must be left intact'
    original = fixtures['one-line']
    menu.write_text(original)
    run(source_install, dict(env, FAIL_MENU_REFRESH='1'), success=False)
    assert menu.read_text() == original, 'failed refresh must restore original'
    assert not list(menu.parent.glob('.lumina-menu-backup-*'))
    run(source_install, env)
    installed_menu = menu.read_text()
    run(installed + ['remove', '--yes', '--keep-pairings'], dict(env, FAIL_MENU_REFRESH='1'), success=False)
    assert menu.read_text() == installed_menu, 'failed removal refresh must restore installed menu'
    assert (home / '.config/omarchy/plugins/lumina').exists(), 'failed removal must preserve the plugin'
    menu.write_text(' {"setup.lumina":{"label":"Customized"}}\n')
    run(source_install, env, success=False)
    assert 'Customized' in menu.read_text(), 'conflicting custom IDs must not be overwritten'
    menu.unlink()
    run(source_install, dict(env, FAIL_MENU_REFRESH='1'), success=False)
    assert not menu.exists(), 'failed first installation must restore absence of menu file'
    run(source_install, env)
    config = home / 'custom-config'
    removed = run(installed + ['remove', '--yes', '--keep-pairings'], dict(env, XDG_CONFIG_HOME=str(config)))
    assert f'in {config}/lumina/sharing;' in removed.stdout, 'identity removal instructions must respect XDG_CONFIG_HOME'
    run(source_install, env)
    removed = run(installed + ['remove', '--yes', '--keep-pairings'], dict(env, XDG_CONFIG_HOME='relative-config'))
    assert f'in {home}/.config/lumina/sharing;' in removed.stdout, 'relative XDG paths must fall back just like the host config resolver'
print('Omarchy menu regressions passed: 9 layouts, update/remove round trips, validation, permissions, and refresh rollback.')
