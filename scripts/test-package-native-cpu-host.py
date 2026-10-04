#!/usr/bin/env python3
"""Standalone bundle fixtures; fake launchers do not prove Linux GPU isolation."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile

scripts = Path(__file__).resolve().parent
with tempfile.TemporaryDirectory(prefix="lumina-native-package-") as folder:
    root = Path(folder)
    source = root / "payload with spaces"
    source.mkdir()
    binary = source / "lumina-host-agent"
    binary.write_text('''#!/usr/bin/env sh
if [ "$1" = "--probe-cpu-encoder" ]; then echo lumina-cpu-encoder-ready/v1
else echo 'lumina-host-agent 0.1.0'; fi
''')
    launcher = source / "lumina-cpu-launch"
    launcher.write_text('#!/usr/bin/env sh\nexec "$@"\n')
    binary.chmod(0o755)
    launcher.chmod(0o755)
    metadata = root / "release-metadata.json"
    metadata.write_text(json.dumps({"schema": "lumina.release-metadata/v1", "version": "0.1.0"}))
    command = ["python3", str(scripts / "package-native-cpu-host.py"), "--source-dir", str(source),
               "--release-metadata", str(metadata), "--output-dir", str(root / "dist"), "--architecture", "x86_64"]
    result = subprocess.run(command, check=True, capture_output=True, text=True)
    archive = Path(result.stdout.strip())
    assert archive.name == "lumina-native-cpu-linux-x86_64-0.1.0.tar.gz"
    unpacked = root / "downloaded"
    with tarfile.open(archive) as package:
        members = package.getmembers()
        assert all(member.name.startswith("lumina-native-cpu/") or member.name == "lumina-native-cpu" for member in members)
        assert all(not member.issym() and not member.islnk() for member in members)
        package.extractall(unpacked)
    bundle = unpacked / "lumina-native-cpu"
    assert not (bundle / "release-metadata.sh").exists()
    manifest = json.loads((bundle / "native-cpu-manifest.json").read_text())
    assert manifest["architecture"] == "x86_64"
    for name, digest in manifest["artifacts"].items():
        assert digest == hashlib.sha256((bundle / "bin" / name).read_bytes()).hexdigest()
    # CLI dry-run follows the same contract as installation, but changes no
    # systemd service or private state. The source checkout is not on its path.
    environment = dict(os.environ, XDG_DATA_HOME=str(root / "new-user-data"), XDG_CONFIG_HOME=str(root / "new-user-config"))
    preview = subprocess.run([str(bundle / "install.sh"), "--bind", "127.0.0.1:4434", "--pairing-address", "omarchy:4434", "--dry-run"],
                             cwd=root, env=environment, check=True, capture_output=True, text=True)
    assert json.loads(preview.stdout)["version"] == "0.1.0"
    first = subprocess.run([str(bundle / "install.sh"), "--pairing-address", "omarchy:4434", "--viewer-name", "My Mac", "--dry-run"],
                           cwd=root, env=environment, check=True, capture_output=True, text=True)
    assert json.loads(first.stdout)["pairing_permissions"] == ["view", "input", "clipboard", "file_transfer"]
    assert not (root / "new-user-data").exists() and not (root / "new-user-config").exists()
    readme = (bundle / "README.txt").read_text()
    assert "--credential-file" not in readme and "--device-password-file" not in readme
    assert "--require-pairing" in readme and "--pairing-device-id" in readme
    assert '"$LUMINA_STATE/identity"' in readme and '"$LUMINA_STATE/trust.json"' in readme
    denied = subprocess.run([str(bundle / "install.sh"), "--credential-file", str(root / "retained-credential")],
                            cwd=root, env=environment, capture_output=True, text=True)
    assert denied.returncode == 2, "The extracted public installer must reject the removed credential option"
    assert not (root / "new-user-data").exists() and not (root / "new-user-config").exists()
    for mutation in ("missing-launcher", "cpu-less", "wrong-version"):
        if mutation == "missing-launcher":
            launcher.unlink()
        else:
            launcher.write_text('#!/usr/bin/env sh\nexec "$@"\n')
            launcher.chmod(0o755)
            binary.write_text("#!/usr/bin/env sh\n" + ("exit 1\n" if mutation == "cpu-less" else "echo 'lumina-host-agent 999.0.0'\n"))
            binary.chmod(0o755)
        failed = subprocess.run(command, capture_output=True, text=True)
        assert failed.returncode != 0, mutation
        assert archive.exists(), "A rejected build must retain the previously complete archive"
print("Native CPU package fixtures passed: standalone contract, dry-run, hashes, missing launcher/CPU/version rejection")
