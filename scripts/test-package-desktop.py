#!/usr/bin/env python3
"""Exercise Windows suffix/staging/package routing without claiming a Windows build."""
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
print("Windows packaging fixture passed: .exe staging, MSI task/output, fresh artifact collection")
