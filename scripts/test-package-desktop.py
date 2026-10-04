#!/usr/bin/env python3
"""Exercise desktop package routing with fake binaries; no platform build claim."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

source = Path(__file__).with_name("package-desktop.sh").resolve()
with tempfile.TemporaryDirectory(prefix="lumina-windows-package-") as folder:
    root = Path(folder)
    scripts = root / "scripts"
    scripts.mkdir()
    shutil.copy2(source, scripts / source.name)
    binaries = root / "rust/target/release"
    binaries.mkdir(parents=True)
    for name in ("lumina-host-agent.exe", "lumina-web-gateway.exe"):
        binary = binaries / name
        binary.write_text("fixture binary\n")
        binary.chmod(0o755)
    commands = root / "commands"
    commands.mkdir()
    uname = commands / "uname"
    uname.write_text('#!/bin/sh\nprintf "MINGW64_NT-10.0\\n"\n')
    uname.chmod(0o755)
    for name in ("release-metadata.sh", "artifact-identity.sh"):
        file = scripts / name
        file.write_text('''#!/bin/bash
while [[ $# -gt 0 ]]; do
 if [[ "$1" == "--output" ]]; then printf '{}\\n' > "$2"; exit 0; fi
 shift
done
''')
        file.chmod(0o755)
    gradle = root / "gradlew"
    gradle.write_text('''#!/usr/bin/env python3
from pathlib import Path
import sys
assert sys.argv[1] == ":app:desktop:packageMsi"
p=Path("app/desktop/build/compose/binaries/main/msi/Lumina.msi")
p.parent.mkdir(parents=True,exist_ok=True)
p.write_bytes(b"fixture" + bytes(1048576))
''')
    gradle.chmod(0o755)
    subprocess.run([str(scripts / source.name)], env=dict(os.environ, SKIP_RUST="1", PATH=f"{commands}:{os.environ['PATH']}"), check=True, capture_output=True)
    assert (root / "dist/lumina-host-bundle/bin/lumina-host-agent.exe").exists()
    assert (root / "dist/lumina-host-bundle/bin/lumina-web-gateway.exe").exists()
    assert (root / "dist/Lumina.msi").exists()
    assert "Lumina.msi" in (root / "dist/SHA256SUMS").read_text()
with tempfile.TemporaryDirectory(prefix="lumina-linux-package-") as folder:
    root = Path(folder)
    scripts = root / "scripts"
    scripts.mkdir()
    for name in ("package-desktop.sh", "package-native-cpu-host.py", "setup-native-cpu.py", "native_cpu_pairing.py"):
        shutil.copy2(source.parent / name, scripts / name)
    payload = root / "build/native-cpu"
    payload.mkdir(parents=True)
    binary = payload / "lumina-host-agent"
    binary.write_text('''#!/bin/sh
if [ "$1" = "--probe-cpu-encoder" ]; then echo lumina-cpu-encoder-ready/v1
else echo 'lumina-host-agent 0.1.0'; fi
''')
    binary.chmod(0o755)
    launcher = payload / "lumina-cpu-launch"
    launcher.write_text('#!/bin/sh\nexec "$@"\n')
    launcher.chmod(0o755)
    commands = root / "commands"
    commands.mkdir()
    uname = commands / "uname"
    uname.write_text('#!/bin/sh\nif [ "$1" = "-m" ]; then echo x86_64; else echo Linux; fi\n')
    uname.chmod(0o755)
    metadata = scripts / "release-metadata.sh"
    metadata.write_text('''#!/bin/bash
while [[ $# -gt 0 ]]; do
 if [[ "$1" == "--output" ]]; then printf '{"schema":"lumina.release-metadata/v1","version":"0.1.0"}\\n' > "$2"; exit 0; fi
 shift
done
''')
    metadata.chmod(0o755)
    identity = scripts / "artifact-identity.sh"
    identity.write_text('''#!/bin/bash
while [[ $# -gt 0 ]]; do
 if [[ "$1" == "--output" ]]; then printf '{}\\n' > "$2"; exit 0; fi
 shift
done
''')
    identity.chmod(0o755)
    subprocess.run([str(scripts / source.name)], env=dict(os.environ, SKIP_RUST="1", SKIP_GRADLE="1", PATH=f"{commands}:{os.environ['PATH']}"),
                   check=True, capture_output=True)
    bundle = root / "dist/lumina-host-bundle"
    assert (bundle / "bin/lumina-host-agent").read_bytes() == binary.read_bytes()
    assert (bundle / "bin/lumina-cpu-launch").read_bytes() == launcher.read_bytes()
    quick_share = (bundle / "share-screen.sh").read_text()
    assert 'HOST_COMMAND=("$DIR/bin/lumina-cpu-launch" lumina-host-agent --codec h264 --encoder cpu)' in quick_share
    archive_name = "lumina-native-cpu-linux-x86_64-0.1.0.tar.gz"
    assert (root / "dist" / archive_name).exists()
    assert archive_name in (root / "dist/SHA256SUMS").read_text()
print("Desktop package fixtures passed: Windows MSI routing, Linux isolated CPU bundles, fresh artifact collection")
