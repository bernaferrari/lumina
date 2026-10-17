#!/usr/bin/env bash
# Install the latest signed stable Linux release. Source builds are an explicit opt-in.
#
#   curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | bash
#
# Environment:
#   LUMINA_REF=v1.2.3             install that signed release instead of the latest one
#   LUMINA_INSTALL_FROM_SOURCE=1  build from Git instead; LUMINA_REF may then be a tag,
#                                 branch or full commit (default: newest vX.Y.Z tag, else main)
#
# Everything runs inside main(), which is called on the very last line, so a
# download cut short by the network only defines functions and changes nothing.
set -euo pipefail

LUMINA_REPOSITORY="bernaferrari/lumina"

refuse_root() {
  if [[ ${EUID:-$(id -u)} -eq 0 ]]; then
    printf '%s\n' \
      "Run the Lumina installer as your desktop user, not as root or with sudo." \
      "Lumina installs into your home folder and runs in your desktop session;" \
      "it asks for administrator approval itself, only for the steps that need it." >&2
    exit 1
  fi
}

valid_ref() {
  [[ $1 =~ ^[A-Za-z0-9][A-Za-z0-9._/-]*$ && $1 != *..* && $1 != */ && $1 != *.lock ]]
}

# Prints the newest vX.Y.Z tag, or nothing when there is none or Git cannot reach
# the repository.
latest_release_tag() {
  command -v git >/dev/null 2>&1 || return 0
  { GIT_TERMINAL_PROMPT=0 git ls-remote --tags --refs "$1" 2>/dev/null || true; } |
    sed -n 's#^[0-9a-f]*[[:space:]]*refs/tags/v\([0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*\)$#\1#p' |
    sort -t. -k1,1n -k2,2n -k3,3n | tail -n 1 | sed 's/^./v&/'
}

source_ref() {
  local ref="${LUMINA_REF:-${LUMINA_BRANCH:-}}"
  if [[ -z $ref ]]; then
    ref="$(latest_release_tag "${LUMINA_REPO:-https://github.com/$LUMINA_REPOSITORY.git}")"
  fi
  printf '%s\n' "${ref:-main}"
}

install_from_source() {
  local here="" ref temporary
  if [[ -n ${BASH_SOURCE[0]:-} && -f ${BASH_SOURCE[0]} ]]; then
    here="$(dirname "${BASH_SOURCE[0]}")"
  fi
  # Run from a checkout: use the installer next to this script; it resolves the ref.
  if [[ -n $here && -f $here/install-source.sh ]]; then
    exec bash "$here/install-source.sh" "$@"
  fi
  ref="$(source_ref)"
  valid_ref "$ref" || { echo "LUMINA_REF is not a valid Git tag, branch or commit: $ref" >&2; exit 1; }
  temporary="$(mktemp -d)"
  trap 'rm -rf "$temporary"' EXIT
  # The source installer comes from the requested ref and builds that same ref.
  curl --proto '=https' --tlsv1.2 -fsSL \
    "https://raw.githubusercontent.com/$LUMINA_REPOSITORY/$ref/omarchy/install-source.sh" \
    -o "$temporary/install-source.sh" ||
    { echo "Could not download the source installer for $ref." >&2; exit 1; }
  LUMINA_REF="$ref" bash "$temporary/install-source.sh" "$@"
}

main() {
  refuse_root
  if [[ "${LUMINA_INSTALL_FROM_SOURCE:-0}" == 1 ]]; then
    install_from_source "$@"
    return
  fi
  command -v python3 >/dev/null || { echo 'Install Python before running the installer.' >&2; exit 1; }
  command -v openssl >/dev/null || { echo 'Install OpenSSL before running the installer.' >&2; exit 1; }
  install_signed_release
}

install_signed_release() {
python3 - <<'LUMINA_BOOTSTRAP'
"""Authenticate the release before executing its installer or asking for sudo."""
import contextlib
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import tarfile
import tempfile
import urllib.error
import urllib.parse
import urllib.request

REPOSITORY = 'bernaferrari/lumina'
FEED = f'https://github.com/{REPOSITORY}/releases/latest/download/lumina-update.json'
MAX_BUNDLE = 256 * 1024 * 1024
PUBLIC_KEY = '-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEAdIRnJXZ475e9iwQe9MEbxl5WOwLYt4KPZDYoTqk3V5Y=\n-----END PUBLIC KEY-----\n'

# These verification helpers mirror update.py; the regression checks their parity.
class UpdateError(Exception):
    pass

def version(value):
    if not isinstance(value, str) or not re.fullmatch(r'(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)', value):
        raise UpdateError('The release has an invalid version.')
    return tuple(map(int, value.split('.')))

def digest(path):
    with open(path, 'rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()

def run(args, timeout=20):
    return subprocess.run(list(map(str, args)), capture_output=True, text=True, timeout=timeout)

def download(url, limit, target=None):
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme != 'https' or parsed.netloc != 'github.com' or not parsed.path.startswith(f'/{REPOSITORY}/releases/'):
        raise UpdateError('The release download address is invalid.')
    request = urllib.request.Request(url, headers={'User-Agent': 'Lumina-Updater/1'})
    with urllib.request.urlopen(request, timeout=30) as response:
        final = urllib.parse.urlsplit(response.url)
        if final.scheme != 'https' or final.hostname not in ('github.com', 'release-assets.githubusercontent.com', 'objects.githubusercontent.com'):
            raise UpdateError('The release download was redirected to an unexpected server.')
        received = 0
        chunks = []
        with open(target, 'wb') if target else contextlib.nullcontext(None) as output:
            while chunk := response.read(64 * 1024):
                received += len(chunk)
                if received > limit:
                    raise UpdateError('The release download is larger than expected.')
                if output:
                    output.write(chunk)
                else:
                    chunks.append(chunk)
        return b''.join(chunks)

def verify_manifest(payload, signature, public_key):
    if len(payload) > 128 * 1024 or len(signature) != 64:
        raise UpdateError('The release signature is invalid.')
    with tempfile.TemporaryDirectory(prefix='lumina-signature-') as directory:
        root = Path(directory)
        (root / 'manifest').write_bytes(payload)
        (root / 'signature').write_bytes(signature)
        checked = run(['openssl', 'pkeyutl', '-verify', '-pubin', '-inkey', public_key,
                       '-rawin', '-in', root / 'manifest', '-sigfile', root / 'signature'])
        if checked.returncode:
            raise UpdateError('The release could not be verified. Nothing was installed.')
    document = json.loads(payload)
    if not isinstance(document, dict) or document.get('schema') != 'lumina.update/v1' or document.get('channel') != 'stable':
        raise UpdateError('This is not a supported stable release.')
    version(document.get('version'))
    return document

def artifact_for(document, architecture):
    architecture = {'arm64': 'aarch64', 'amd64': 'x86_64'}.get(architecture, architecture)
    artifacts = document.get('artifacts', {})
    artifact = artifacts.get('linux-' + architecture) if isinstance(artifacts, dict) else None
    if not isinstance(artifact, dict):
        raise UpdateError('There is no release for this computer yet.')
    name = artifact.get('name', '')
    expected = f'lumina-host-linux-{architecture}-{document["version"]}.tar.gz'
    if name != expected or artifact.get('url') != f'https://github.com/{REPOSITORY}/releases/download/v{document["version"]}/{name}':
        raise UpdateError('The release artifact does not match its version.')
    size = artifact.get('size')
    checksum = artifact.get('sha256')
    if type(size) is not int or not 0 < size <= MAX_BUNDLE or not isinstance(checksum, str) or not re.fullmatch('[0-9a-f]{64}', checksum):
        raise UpdateError('The release artifact metadata is invalid.')
    return artifact

def unpack(archive, destination):
    with tarfile.open(archive) as bundle:
        entries = bundle.getmembers()
        if len(entries) > 300 or sum(item.size for item in entries) > 512 * 1024 * 1024:
            raise UpdateError('The release archive is larger than expected.')
        for entry in entries:
            name = Path(entry.name)
            if name.is_absolute() or '..' in name.parts or name.parts[:1] != ('lumina-host',) or not (entry.isfile() or entry.isdir()):
                raise UpdateError('The release archive contains an unsafe entry.')
        bundle.extractall(destination, filter='data')
    root = destination / 'lumina-host'
    binary = root / 'bin/lumina-host-agent'
    if not binary.is_file() or not os.access(binary, os.X_OK):
        raise UpdateError('The release host is missing.')
    return root


def main():
    if platform.system() != 'Linux' or platform.machine() not in ('x86_64', 'aarch64', 'arm64'):
        raise UpdateError('This installer supports Linux x86_64 and ARM64.')
    # LUMINA_REF=vX.Y.Z pins one signed release; branches and commits need a source build.
    pinned = os.environ.get('LUMINA_REF', '')
    if pinned and not re.fullmatch(r'v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)', pinned):
        raise UpdateError('LUMINA_REF must be a release tag such as v1.2.3. '
                          'Use LUMINA_INSTALL_FROM_SOURCE=1 to build a branch or commit.')
    feed = f'https://github.com/{REPOSITORY}/releases/download/{pinned}/lumina-update.json' if pinned else FEED
    with tempfile.TemporaryDirectory(prefix='lumina-install-') as directory:
        root = Path(directory)
        key = root / 'update-public.pem'
        key.write_text(PUBLIC_KEY)
        payload = download(feed, 128 * 1024)
        signature = download(feed + '.sig', 64)
        document = verify_manifest(payload, signature, key)
        if pinned and document['version'] != pinned[1:]:
            raise UpdateError(f'The signed release is not {pinned}. Nothing was installed.')
        artifact = artifact_for(document, platform.machine())
        archive = root / 'host.tar.gz'
        print(f'Downloading verified Lumina {document["version"]}…', flush=True)
        download(artifact['url'], artifact['size'], archive)
        if archive.stat().st_size != artifact['size'] or digest(archive) != artifact['sha256']:
            raise UpdateError('The release download is incomplete or damaged. Nothing was installed.')
        bundle = unpack(archive, root / 'unpacked')
        installer = bundle / 'omarchy/install-release.py'
        if not installer.is_file():
            raise UpdateError('The release installer is missing. Nothing was installed.')
        installed = subprocess.run(['python3', installer, '--bundle', bundle], check=False)
        if installed.returncode not in (0, 2):
            raise UpdateError('Installation did not finish. Follow the message above and try again.')
        # 2 means installed, with an actionable input-permission step still required.
        # Preserve that result and the installer's useful output without exposing a
        # temporary command/path or falsely reporting a failed installation.
        return installed.returncode


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (UpdateError, OSError, ValueError, subprocess.SubprocessError) as error:
        raise SystemExit(f'Lumina could not be installed: {error}')
LUMINA_BOOTSTRAP
}

main "$@"
