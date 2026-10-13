#!/usr/bin/env python3
"""Preserve the published update feed, or fail before signing a replacement."""
import argparse
import json
from pathlib import Path
import re
import subprocess


def preserve(repository, output):
    if not re.fullmatch(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+', repository):
        raise RuntimeError('Invalid release repository.')
    # A successful listing distinguishes no published release from unavailable
    # GitHub/authentication. Never interpret a failed request as an empty feed.
    metadata = subprocess.run(['gh', 'api', f'repos/{repository}/releases?per_page=100',
                               '--paginate', '--slurp'], capture_output=True, text=True, timeout=60)
    if metadata.returncode:
        raise RuntimeError('Could not read previous releases. Publishing stopped; try again after GitHub is reachable.')
    pages = json.loads(metadata.stdout)
    releases = [item for page in pages for item in page]
    previous = next((item for item in releases if not item.get('draft') and not item.get('prerelease')), None)
    if previous is None:
        print('No published stable release; creating the first update feed.')
        return
    tag = previous.get('tag_name', '')
    if not re.fullmatch(r'v\d+\.\d+\.\d+', tag):
        raise RuntimeError('Previous stable release has an unexpected tag. Review it before publishing.')
    required = {'appcast.xml', 'appcast.xml.sig'}
    if not required.issubset({asset.get('name') for asset in previous.get('assets', [])}):
        raise RuntimeError('Previous release is missing its update feed or signature. Restore both before publishing.')
    output.mkdir(parents=True, exist_ok=True)
    downloaded = subprocess.run(['gh', 'release', 'download', tag, '--repo', repository,
                                 '--pattern', 'appcast.xml', '--pattern', 'appcast.xml.sig',
                                 '--dir', str(output), '--clobber'], capture_output=True, text=True, timeout=60)
    if downloaded.returncode or any(not (output / name).is_file() for name in required):
        raise RuntimeError('Could not download the previous update feed. Publishing stopped to preserve existing updates.')
    print(f'Preserved update feed from {tag}; its signature is checked before reuse.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repository', required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    try:
        preserve(args.repository, args.output)
    except (RuntimeError, ValueError, OSError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error))
