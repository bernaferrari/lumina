#!/usr/bin/env python3
"""Exercise the production invitation channel in independent JVM processes.

Requires only kotlinc and Java; does not start UI, networking sessions, or a host.
--compiled-jar reuses the same compiled production seam on another OS.
"""

import argparse
import base64
import hashlib
import os
from pathlib import Path
import queue
import shutil
import socket
import stat
import struct
import subprocess
import tempfile
import threading


ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "app/desktop/src/desktopMain/kotlin/com/lumina/desktop/DesktopInvitationInstance.kt"
PROBE = ROOT / "app/desktop/src/desktopTest/kotlin/com/lumina/desktop/DesktopInvitationProcessProbe.kt"
PROTOCOL = 0x4C554D31
URI = "lumina://connect?deviceId=fixture&supportCode=fixture-only"
SECOND_URI = "lumina://host?data=fixture-only"


class Viewer:
    def __init__(self, java: str, jar: Path, directory: Path, *arguments: str):
        self.messages: queue.Queue[str] = queue.Queue()
        self.process = subprocess.Popen(
            [java, "-Xmx64m", "-cp", str(jar), "com.lumina.desktop.DesktopInvitationProcessProbe", str(directory), *arguments],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
        self.reader = threading.Thread(target=self.read, daemon=True)
        self.reader.start()

    def read(self):
        for line in self.process.stdout:
            self.messages.put(line.rstrip("\n"))

    def expect(self, value: str):
        actual = self.messages.get(timeout=10)
        assert actual == value, f"Unexpected probe event (expected {value.split(':')[0]})"

    def stop(self):
        if self.process.poll() is None:
            self.process.stdin.write("close\n")
            self.process.stdin.flush()
            self.process.wait(timeout=10)
        assert self.process.returncode == 0, "Invitation probe failed"
        assert not self.process.stderr.read(), "Invitation probe unexpectedly logged an error"

    def abort(self):
        if self.process.poll() is None:
            self.process.kill()
            self.process.wait(timeout=10)


def link_event(uri: str) -> str:
    return "LINK:" + hashlib.sha256(uri.encode()).hexdigest()


def invoke(java: str, jar: Path, directory: Path, *arguments: str):
    result = subprocess.run(
        [java, "-Xmx64m", "-cp", str(jar), "com.lumina.desktop.DesktopInvitationProcessProbe", str(directory), *arguments],
        input="close\n", capture_output=True, text=True, timeout=12,
    )
    assert result.returncode == 0, "Invitation launcher failed"
    assert result.stdout.strip() == "FORWARDED", "Second launcher did not exit after delivery"
    assert not result.stderr, "Invitation launcher unexpectedly logged an error"


def bad_client(directory: Path, *, token: bytes | None = None, size: int | None = None, payload: bytes = b"", partial=False):
    port, encoded = (directory / "viewer.endpoint").read_text().splitlines()
    authentication = token if token is not None else base64.b64decode(encoded)
    with socket.create_connection(("127.0.0.1", int(port)), timeout=2) as client:
        client.settimeout(3)
        frame = struct.pack(">I", PROTOCOL) + authentication
        if not partial:
            frame += struct.pack(">i", len(payload) if size is None else size) + payload
        try:
            client.sendall(frame)
            acknowledgement = client.recv(4)
        except ConnectionResetError:
            # The listener closes a rejected socket with unread request bytes
            # still queued, which the kernel reports as a reset: no acknowledgement.
            acknowledgement = b""
        assert not acknowledgement, "Malformed or unauthorized invitation was acknowledged"


def run(java: str, jar: Path, temporary: Path):
    directory = temporary / "private/runtime"
    directory.parent.mkdir()
    primary = Viewer(java, jar, directory, URI)
    try:
        primary.expect(link_event(URI))
        primary.expect("READY")
        endpoint = directory / "viewer.endpoint"
        assert URI.encode() not in endpoint.read_bytes(), "An invitation was persisted"
        if os.name != "nt":
            assert stat.S_IMODE(directory.stat().st_mode) == 0o700
            assert stat.S_IMODE(endpoint.stat().st_mode) == 0o600
            assert stat.S_IMODE((directory / "viewer.lock").stat().st_mode) == 0o600
        invoke(java, jar, directory, SECOND_URI)
        primary.expect(link_event(SECOND_URI))
        invoke(java, jar, directory, SECOND_URI)
        primary.expect(link_event(SECOND_URI))
        invoke(java, jar, directory)
        primary.expect("FOCUS")
        bad_client(directory, token=bytes(32), payload=URI.encode())
        bad_client(directory, size=16385)
        bad_client(directory, payload=b"\xff\xfe")
        bad_client(directory, payload=b"https://example.invalid/")
        bad_client(directory, payload=b"lumina://connect?code=one\nexecute")
        bad_client(directory, partial=True)
        # Rejection and a stalled client leave the real listener usable.
        invoke(java, jar, directory, URI)
        primary.expect(link_event(URI))
        assert primary.messages.empty(), "Rejected clients reached the app"
        primary.stop()
        primary.expect("CLOSED")
        assert not endpoint.exists(), "Endpoint survived normal shutdown"
    finally:
        primary.abort()

    # File lock ownership is released by the OS after a crashed primary. Its
    # stale endpoint is replaced by the next process rather than used forever.
    crashed = Viewer(java, jar, directory)
    crashed.expect("FOCUS")
    crashed.expect("READY")
    stale = (directory / "viewer.endpoint").read_bytes()
    crashed.abort()
    replacement = Viewer(java, jar, directory, URI)
    try:
        replacement.expect(link_event(URI))
        replacement.expect("READY")
        assert (directory / "viewer.endpoint").read_bytes() != stale
        replacement.stop()
    finally:
        replacement.abort()

    if os.name != "nt":
        # An attacker-controlled symlink or broadly readable directory cannot
        # publish a token or cause the viewer to read a different owner's file.
        directory.chmod(0o755)
        unsafe = subprocess.run([java, "-Xmx64m", "-cp", str(jar), "com.lumina.desktop.DesktopInvitationProcessProbe", str(directory)], capture_output=True, text=True, timeout=10)
        assert unsafe.returncode != 0 and not (directory / "viewer.endpoint").exists()
        directory.chmod(0o700)
        target = temporary / "untouched"
        target.write_text("unchanged")
        (directory / "viewer.endpoint").symlink_to(target)
        unsafe = subprocess.run([java, "-Xmx64m", "-cp", str(jar), "com.lumina.desktop.DesktopInvitationProcessProbe", str(directory)], capture_output=True, text=True, timeout=10)
        assert unsafe.returncode != 0 and target.read_text() == "unchanged"
        (directory / "viewer.endpoint").unlink()
    print("Desktop invitation production IPC passed: cold delivery, second-JVM links/focus, authentication, bounded malformed input, shutdown/crash recovery, private endpoint ownership")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--compiled-jar", type=Path)
    parser.add_argument("--java", default=shutil.which("java"))
    args = parser.parse_args()
    if not args.java:
        parser.error("Java is required")
    with tempfile.TemporaryDirectory(prefix="lumina-invitation-process-") as folder:
        temporary = Path(folder)
        jar = args.compiled_jar or temporary / "invitation-probe.jar"
        if not args.compiled_jar:
            compiler = shutil.which("kotlinc")
            if not compiler:
                parser.error("kotlinc or --compiled-jar is required")
            subprocess.run([compiler, str(SOURCE), str(PROBE), "-jvm-target", "17", "-include-runtime", "-d", str(jar)],
                           env=dict(os.environ, JAVA_OPTS="-Xmx256m"), check=True, capture_output=True, timeout=240)
        run(args.java, jar.resolve(), temporary)


if __name__ == "__main__":
    main()
