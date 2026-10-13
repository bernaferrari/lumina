#!/usr/bin/env python3
"""Exercise the exact publishing helper with a disposable GitHub CLI fixture."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
with tempfile.TemporaryDirectory(prefix='lumina-feed-test-') as directory:
    root = Path(directory)
    gh = root / 'gh'
    gh.write_text('''#!/usr/bin/env python3
import json,os,pathlib,sys
args=sys.argv[1:]
if args[0]=='api':
 print(os.environ['FIXTURE_RELEASES']); sys.exit(int(os.environ.get('FIXTURE_API_EXIT','0')))
pathlib.Path(os.environ['FIXTURE_CALL']).write_text(json.dumps(args))
if os.environ.get('FIXTURE_DOWNLOAD_EXIT'): sys.exit(1)
out=pathlib.Path(args[args.index('--dir')+1]); out.mkdir(exist_ok=True)
(out/'appcast.xml').write_text('<rss/>')
if not os.environ.get('FIXTURE_PARTIAL'): (out/'appcast.xml.sig').write_bytes(b'signed')
''')
    gh.chmod(0o755)
    previous = {'tag_name': 'v1.2.3', 'draft': False, 'prerelease': False,
                'assets': [{'name': 'appcast.xml'}, {'name': 'appcast.xml.sig'}]}
    def attempt(name, releases, success, **changes):
        output = root / name
        call = root / f'{name}.call'
        env = dict(os.environ, PATH=str(root) + os.pathsep + os.environ['PATH'],
                   FIXTURE_RELEASES=json.dumps(releases), FIXTURE_CALL=str(call))
        env.update(changes)
        result = subprocess.run([sys.executable, str(ROOT/'scripts/fetch-previous-appcast.py'),
                                 '--repository','owner/lumina','--output',str(output)],
                                env=env, text=True, capture_output=True)
        assert (result.returncode == 0) == success, (name, result.stdout, result.stderr)
        return output, call
    output, call = attempt('first', [[]], True)
    assert not output.exists() and not call.exists()
    output, call = attempt('existing', [[dict(previous, draft=True), previous]], True)
    assert (output/'appcast.xml.sig').is_file()
    assert json.loads(call.read_text())[2] == 'v1.2.3'
    attempt('api-offline', [[]], False, FIXTURE_API_EXIT='1')
    attempt('missing-signature', [[dict(previous, assets=[{'name':'appcast.xml'}])]], False)
    attempt('download-failed', [[previous]], False, FIXTURE_DOWNLOAD_EXIT='1')
    attempt('partial-download', [[previous]], False, FIXTURE_PARTIAL='1')
    attempt('paginated', [[dict(previous, prerelease=True)], [previous]], True)
    attempt('unexpected-tag', [[dict(previous, tag_name='--delete')]], False)
workflow=(ROOT/'.github/workflows/release-host.yml').read_text()
step=workflow.split('- name: Preserve the previous macOS feed',1)[1].split('- name: Sign release metadata',1)[0]
assert 'scripts/fetch-previous-appcast.py' in step and '|| true' not in step
print('Previous update feed: first release, preserved feed, pagination and five fail-closed cases passed.')
