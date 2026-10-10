#!/usr/bin/env python3
"""Embed the pinned Sparkle framework and Lumina bridge before sealing a macOS app."""
import argparse
import base64
import hashlib
from pathlib import Path
import plistlib
import shutil
import subprocess
import tarfile
import urllib.request

ROOT = Path(__file__).resolve().parent.parent
VERSION = '2.10.0'
SHA256 = 'c2bf58aa8387266ac179357b1415d6f2635f044da8be41042af32425dae6da0c'
URL = f'https://github.com/sparkle-project/Sparkle/releases/download/{VERSION}/Sparkle-{VERSION}.tar.xz'


def run(*args):
    return subprocess.run(list(map(str, args)), check=True, capture_output=True).stdout


def public_key():
    encoded = run('openssl', 'pkey', '-pubin', '-in', ROOT / 'distribution/updates/update-public.pem', '-outform', 'DER')
    if len(encoded) != 44 or encoded[:12].hex() != '302a300506032b6570032100':
        raise ValueError('Expected an Ed25519 release key.')
    return base64.b64encode(encoded[12:]).decode()


def framework(cache):
    archive = cache / f'Sparkle-{VERSION}.tar.xz'
    cache.mkdir(parents=True, exist_ok=True)
    if not archive.is_file() or hashlib.sha256(archive.read_bytes()).hexdigest() != SHA256:
        temporary = archive.with_suffix('.download')
        try:
            with urllib.request.urlopen(URL, timeout=60) as source, temporary.open('wb') as target:
                shutil.copyfileobj(source, target)
            if hashlib.sha256(temporary.read_bytes()).hexdigest() != SHA256:
                raise ValueError('The Sparkle dependency checksum did not match.')
            temporary.replace(archive)
        finally:
            temporary.unlink(missing_ok=True)
    extracted = cache / VERSION
    if not (extracted / 'Sparkle.framework').is_dir():
        extracted.mkdir(exist_ok=True)
        with tarfile.open(archive) as package:
            package.extractall(extracted, filter='data')
    return extracted / 'Sparkle.framework'


def build_bridge(framework_path, destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    run('xcrun', 'clang', '-dynamiclib', '-fobjc-arc', '-std=gnu11', '-arch', 'arm64', '-arch', 'x86_64',
        '-mmacosx-version-min=13.0', '-F', framework_path.parent, '-framework', 'Cocoa', '-framework', 'Sparkle',
        '-Wl,-rpath,@loader_path', ROOT / 'app/desktop/native/LuminaUpdater.m', '-o', destination)


def sign(path, identity, keychain=None):
    args = ['codesign', '--force', '--options', 'runtime', '--preserve-metadata=entitlements', '--sign', identity]
    if identity != '-':
        args.append('--timestamp')
    if keychain:
        args += ['--keychain', str(keychain)]
    run(*args, path)


def prepare(app, cache, identity='-', keychain=None):
    if app.suffix != '.app' or not app.is_dir():
        raise ValueError('Supply a prepared Lumina.app image.')
    source = framework(cache)
    destination = app / 'Contents/Frameworks'
    destination.mkdir(parents=True, exist_ok=True)
    target = destination / 'Sparkle.framework'
    if target.exists():
        shutil.rmtree(target)
    shutil.copytree(source, target, symlinks=True)
    licenses = app / 'Contents/Resources'
    licenses.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source.parent / 'LICENSE', licenses / 'Sparkle-LICENSE.txt')
    bridge = destination / 'libLuminaUpdater.dylib'
    build_bridge(source, bridge)
    info = app / 'Contents/Info.plist'
    document = plistlib.loads(info.read_bytes())
    if document.get('CFBundleIdentifier') != 'com.lumina.desktop':
        raise ValueError('The app is not the Lumina release bundle.')
    document.update(SUFeedURL='https://github.com/bernaferrari/luminaflex/releases/latest/download/appcast.xml',
                    SUPublicEDKey=public_key(), SUEnableAutomaticChecks=True,
                    SUAllowsAutomaticUpdates=False, SUAutomaticallyUpdate=False, SUSendProfileInfo=False)
    document['CFBundleShortVersionString'] = run(ROOT / 'scripts/release-metadata.sh', '--version-only').decode().strip()
    document['LSMinimumSystemVersion'] = '13.0'
    info.write_bytes(plistlib.dumps(document))
    # Re-sign nested Mach-O files and bundles with the app's own identity to
    # satisfy hardened runtime library validation. Sign the outer app last.
    magic = {b'\xcf\xfa\xed\xfe', b'\xce\xfa\xed\xfe', b'\xca\xfe\xba\xbe', b'\xca\xfe\xba\xbf'}
    for entry in sorted(target.rglob('*')):
        if entry.is_file() and not entry.is_symlink():
            with entry.open('rb') as source_file:
                if source_file.read(4) in magic:
                    sign(entry, identity, keychain)
    for entry in sorted(target.rglob('*'), key=lambda path: len(path.parts), reverse=True):
        if entry.suffix in ('.app', '.xpc') and entry.is_dir():
            sign(entry, identity, keychain)
    for entry in (target, bridge, app):
        sign(entry, identity, keychain)
    run('codesign', '--verify', '--deep', '--strict', app)
    print(f'Embedded Sparkle {VERSION} and the session-protected updater in {app}.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--app', type=Path, required=True)
    parser.add_argument('--cache', type=Path, default=ROOT / 'build/sparkle')
    parser.add_argument('--identity', default='-')
    parser.add_argument('--keychain', type=Path)
    args = parser.parse_args()
    prepare(args.app, args.cache, args.identity, args.keychain)
