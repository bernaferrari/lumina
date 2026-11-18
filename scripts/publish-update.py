#!/usr/bin/env python3
"""Prepare signed GitHub release assets; never publish or upload a private key."""
import argparse
import base64
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
REPOSITORY = 'bernaferrari/lumina'
PUBLIC_KEY = ROOT / 'distribution/updates/update-public.pem'
SPARKLE = 'http://www.andymatuschak.org/xml-namespaces/sparkle'
ET.register_namespace('sparkle', SPARKLE)


def run(*args):
    return subprocess.run(list(map(str, args)), check=True, capture_output=True).stdout


def sha(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def validate_version(value):
    if not re.fullmatch(r'(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)', value):
        raise ValueError('Use a stable major.minor.patch release version.')
    return value


def public_bytes(key):
    return run('openssl', 'pkey', '-in', key, '-pubout')


def sign(path, key):
    return run('openssl', 'pkeyutl', '-sign', '-inkey', key, '-rawin', '-in', path)


def initialize_key(private):
    private = private.expanduser().resolve()
    if private.exists() or PUBLIC_KEY.exists():
        raise ValueError('An update key already exists; do not overwrite a deployed trust anchor.')
    private.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    fd = os.open(private, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    os.close(fd)
    try:
        run('openssl', 'genpkey', '-algorithm', 'ED25519', '-out', private)
        PUBLIC_KEY.parent.mkdir(parents=True, exist_ok=True)
        PUBLIC_KEY.write_bytes(public_bytes(private))
    except Exception:
        private.unlink(missing_ok=True)
        raise
    print(f'Private signing key saved to {private}; keep it private and backed up.')
    print(f'Public trust anchor saved to {PUBLIC_KEY}.')


def package_host(binary, output, release_version, architecture, source_revision=None):
    validate_version(release_version)
    if architecture not in ('x86_64', 'aarch64'):
        raise ValueError('Unsupported host architecture.')
    if run(binary, '--version').decode().strip() != f'lumina-host-agent {release_version}':
        raise ValueError('The host version does not match this release.')
    if source_revision is not None:
        actual = run('python3', ROOT / 'scripts/native-source-identity.py', ROOT, '--require-clean').decode().strip()
        if actual != source_revision:
            raise ValueError('The release source must be the current clean checkout.')
    output.mkdir(parents=True, exist_ok=True)
    archive = output / f'lumina-host-linux-{architecture}-{release_version}.tar.gz'
    with tempfile.TemporaryDirectory() as directory:
        payload = Path(directory) / 'lumina-host'
        (payload / 'bin').mkdir(parents=True)
        shutil.copy2(binary, payload / 'bin/lumina-host-agent')
        shutil.copytree(ROOT / 'omarchy', payload / 'omarchy', ignore=shutil.ignore_patterns('__pycache__'))
        shutil.copy2(PUBLIC_KEY, payload / 'omarchy/update-public.pem')
        identity = {'version': release_version, 'architecture': architecture}
        if source_revision is not None:
            identity['source_revision'] = source_revision
        (payload / 'release.json').write_text(json.dumps(identity))
        with tarfile.open(archive, 'w:gz') as target:
            target.add(payload, arcname='lumina-host')
    return archive


def release_assets(output, release_version, key, hosts, mac_archive=None, previous_appcast=None):
    validate_version(release_version)
    if PUBLIC_KEY.read_bytes() != public_bytes(key):
        raise ValueError('The release signing key does not match the pinned public key.')
    output.mkdir(parents=True, exist_ok=True)
    artifacts = {}
    for host in hosts:
        match = re.fullmatch(r'lumina-host-linux-(x86_64|aarch64)-' + re.escape(release_version) + r'\.tar\.gz', host.name)
        if not match:
            raise ValueError('Unexpected host archive name or version.')
        artifacts['linux-' + match[1]] = {'name': host.name, 'size': host.stat().st_size, 'sha256': sha(host),
            'url': f'https://github.com/{REPOSITORY}/releases/download/v{release_version}/{host.name}'}
    if not artifacts:
        raise ValueError('At least one Linux host archive is required.')
    manifest = output / 'lumina-update.json'
    manifest.write_text(json.dumps({'schema': 'lumina.update/v1', 'version': release_version,
                                   'channel': 'stable', 'artifacts': artifacts}, sort_keys=True) + '\n')
    (output / 'lumina-update.json.sig').write_bytes(sign(manifest, key))
    appcast = output / 'appcast.xml'
    if mac_archive:
        if mac_archive.name != f'Lumina-{release_version}.dmg':
            raise ValueError('Unexpected macOS archive name.')
        # jpackage's zero-major offset must match the installed CFBundleVersion.
        parts = release_version.split('.')
        bundle_version = '.'.join([str(int(parts[0]) + 1), *parts[1:]])
        channel = ET.SubElement(ET.Element('rss', version='2.0'), 'channel')
        ET.SubElement(channel, 'title').text = 'Lumina updates'
        item = ET.SubElement(channel, 'item')
        ET.SubElement(item, 'title').text = f'Lumina {release_version}'
        ET.SubElement(item, f'{{{SPARKLE}}}version').text = bundle_version
        ET.SubElement(item, f'{{{SPARKLE}}}shortVersionString').text = release_version
        ET.SubElement(item, f'{{{SPARKLE}}}minimumSystemVersion').text = '13.0'
        ET.SubElement(item, f'{{{SPARKLE}}}hardwareRequirements').text = 'arm64'
        ET.SubElement(item, 'enclosure', {
            'url': f'https://github.com/{REPOSITORY}/releases/download/v{release_version}/{mac_archive.name}',
            'length': str(mac_archive.stat().st_size), 'type': 'application/octet-stream',
            f'{{{SPARKLE}}}edSignature': base64.b64encode(sign(mac_archive, key)).decode(),
        })
        rss = ET.Element('rss', version='2.0')
        rss.append(channel)
        ET.ElementTree(rss).write(appcast, encoding='utf-8', xml_declaration=True)
    elif previous_appcast:
        run('openssl', 'pkeyutl', '-verify', '-pubin', '-inkey', PUBLIC_KEY, '-rawin',
            '-in', previous_appcast, '-sigfile', Path(str(previous_appcast) + '.sig'))
        shutil.copyfile(previous_appcast, appcast)
    else:
        rss = ET.Element('rss', version='2.0')
        ET.SubElement(ET.SubElement(rss, 'channel'), 'title').text = 'Lumina updates'
        ET.ElementTree(rss).write(appcast, encoding='utf-8', xml_declaration=True)
    (output / 'appcast.xml.sig').write_bytes(sign(appcast, key))
    print(f'Signed release metadata prepared in {output}.')



ACCEPTANCE_CASES = ('fresh_install', 'paired_viewer_video', 'interrupted_update', 'update_retry')


def verify_candidate(output, source_revision, evidence):
    """Verify exact staged Linux assets and the acceptance record, without network access."""
    if not re.fullmatch(r'(?:[0-9a-f]{40}|[0-9a-f]{64})', source_revision):
        raise ValueError('Use the complete accepted Git source commit.')
    spec = importlib.util.spec_from_file_location('release_verifier', ROOT / 'omarchy' / 'update.py')
    verifier = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(verifier)
    manifest = output / 'lumina-update.json'
    signature = output / 'lumina-update.json.sig'
    feed = verifier.verify_manifest(manifest.read_bytes(), signature.read_bytes(), PUBLIC_KEY)
    qualified = json.loads(evidence.read_text())
    if (not isinstance(qualified, dict) or qualified.get('schema') != 'lumina.release-acceptance/v1'
            or qualified.get('source_revision') != source_revision
            or qualified.get('manifest_sha256') != sha(manifest)):
        raise ValueError('Acceptance evidence does not match the signed release and source commit.')
    artifacts = feed.get('artifacts')
    results = qualified.get('results')
    if not isinstance(artifacts, dict) or not artifacts or not isinstance(results, dict):
        raise ValueError('The candidate needs signed artifacts and recorded acceptance.')
    for target in sorted(artifacts):
        if target not in ('linux-x86_64', 'linux-aarch64'):
            raise ValueError(f'Unexpected Linux release target {target}.')
        architecture = target.removeprefix('linux-')
        artifact = verifier.artifact_for(feed, architecture)
        archive = output / artifact['name']
        if archive.stat().st_size != artifact['size'] or sha(archive) != artifact['sha256']:
            raise ValueError(f'{artifact["name"]} does not match the signed bytes.')
        record = results.get(target)
        if (not isinstance(record, dict) or record.get('sha256') != artifact['sha256']
                or any(record.get(case) != 'passed' for case in ACCEPTANCE_CASES)):
            raise ValueError(f'{target} is missing passing acceptance for its exact archive.')
        with tempfile.TemporaryDirectory(prefix='lumina-candidate-') as directory:
            bundle = verifier.unpack(archive, Path(directory))
            identity = json.loads((bundle / 'release.json').read_text())
        if identity != {'version': feed['version'], 'architecture': architecture, 'source_revision': source_revision}:
            raise ValueError(f'{target} package identity does not match the accepted build.')
    if set(results) != set(artifacts):
        raise ValueError('Acceptance records contain artifacts outside the signed manifest.')
    print(f'Qualified {len(artifacts)} signed Linux archive(s) for {source_revision}.')

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest='command', required=True)
    initialize = actions.add_parser('init-key')
    initialize.add_argument('--private-key', type=Path, required=True)
    host = actions.add_parser('package-host')
    host.add_argument('--binary', type=Path, required=True)
    host.add_argument('--output', type=Path, required=True)
    host.add_argument('--version', required=True)
    host.add_argument('--architecture', required=True)
    host.add_argument('--release-source')
    release = actions.add_parser('metadata')
    release.add_argument('--output', type=Path, required=True)
    release.add_argument('--version', required=True)
    release.add_argument('--private-key', type=Path, required=True)
    release.add_argument('--host', action='append', type=Path, required=True)
    release.add_argument('--mac-archive', type=Path)
    release.add_argument('--previous-appcast', type=Path)
    verify = actions.add_parser('verify-candidate')
    verify.add_argument('--output', type=Path, required=True, help='Directory containing the signed release files')
    verify.add_argument('--source', required=True, help='Full Git commit accepted by the release owner')
    verify.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    if args.command == 'init-key':
        initialize_key(args.private_key)
    elif args.command == 'package-host':
        print(package_host(args.binary.resolve(), args.output, args.version, args.architecture, args.release_source))
    elif args.command == 'verify-candidate':
        verify_candidate(args.output, args.source, args.evidence)
    else:
        release_assets(args.output, args.version, args.private_key, args.host, args.mac_archive, args.previous_appcast)


if __name__ == '__main__':
    main()
