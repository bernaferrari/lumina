#!/usr/bin/env python3
"""Private state and request bodies for the local relay demo. Never prints secrets."""
import base64
import fcntl
import json
import os
from pathlib import Path
import re
import secrets
import stat
import sys
from urllib.parse import urlsplit


class DemoStateError(ValueError):
    pass


def private_path(path, directory=False):
    if not os.path.lexists(path):
        return
    info = path.lstat()
    expected = stat.S_ISDIR if directory else stat.S_ISREG
    if not expected(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise DemoStateError("Demo state must contain private files owned by you; existing files were retained")


def write_private(path, value):
    private_path(path)
    temporary = path.with_name(f".{path.name}.{secrets.token_hex(8)}.tmp")
    descriptor = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(descriptor, "w") as output:
            output.write(value)
            output.flush()
            os.fsync(output.fileno())
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def text(path, maximum=65536):
    private_path(path)
    if path.stat().st_size > maximum:
        raise DemoStateError("Demo state is too large; existing files were retained")
    return path.read_text()


def secret(value, maximum=4096):
    if not isinstance(value, str) or not 1 <= len(value) <= maximum or any(ord(c) < 33 or ord(c) > 126 for c in value):
        raise DemoStateError("The relay returned invalid registration data")
    return value


def check_pairing(root, relay, bind, device_id):
    raw = text(root / "pairing.lumina").strip()
    if not raw.startswith("lumina://host?data="):
        raise DemoStateError("The retained invitation is invalid; use a new demo folder")
    encoded = raw.removeprefix("lumina://host?data=")
    if not re.fullmatch(r"[A-Za-z0-9_-]+={0,2}", encoded):
        raise DemoStateError("The retained invitation is invalid; use a new demo folder")
    profile = json.loads(base64.b64decode(encoded + "=" * (-len(encoded) % 4), altchars=b"-_", validate=True))
    credential = secret(profile.get("credential"), 512)
    certificate = (root / "identity/host-cert.der").read_bytes()
    if (type(profile.get("version")) is not int or profile.get("version") != 1 or profile.get("deviceId") != "demo-viewer"
            or profile.get("address") != bind or profile.get("relayDeviceId") != device_id
            or profile.get("relayUrl") != relay or profile.get("relayRoutingPassword") != text(root / "relay-routing-password").strip()
            or credential in (profile.get("relayRoutingPassword"), text(root / "relay-token").strip())
            or not 64 <= len(certificate) <= 16384 or certificate[0] != 0x30
            or profile.get("certificate") != base64.b64encode(certificate).decode()
            or profile.get("permissions") != ["view", "input", "clipboard", "file_transfer"]):
        raise DemoStateError("The retained invitation does not match this demo; existing identity and trust were retained")
    stored = text(root / "device-trust.json")
    if stored.startswith("lumina-trust:v2:"):
        # The shell invokes --check-pairing after this structural check. Python
        # must not duplicate vault encryption or read the private wrapping key.
        private_path(root / "device-trust.key")
        return
    trust = json.loads(stored)
    device = trust.get("devices", {}).get("demo-viewer", {})
    if (type(trust.get("schema")) is not int or trust.get("schema") != 1
            or trust.get("host_certificate_b64") != profile["certificate"]
            or device.get("device_id") != profile["deviceId"] or device.get("status") != "active"
            or device.get("credential") != credential or device.get("scopes") != profile["permissions"]
            or type(device.get("credential_version")) is not int or device["credential_version"] < 1
            or device.get("revoked_at_ms") is not None):
        raise DemoStateError("The invitation no longer has its active device permission; existing identity and trust were retained")



def run(action, root, relay, bind, platform):
    root = Path(root).expanduser().absolute()
    url = urlsplit(relay)
    if (url.scheme not in ("https", "http") or not url.hostname or url.username or url.password or url.query or url.fragment
            or url.path or (url.scheme == "http" and url.hostname not in ("localhost", "127.0.0.1", "::1"))):
        raise DemoStateError("Use an HTTPS relay origin or loopback HTTP, without credentials or URL parameters")
    if not re.fullmatch(r"(?:127\.0\.0\.1|\[::1\]):[1-9][0-9]{0,4}", bind) or not 1 <= int(bind.rsplit(":", 1)[1]) <= 65535:
        raise DemoStateError("This local demo requires a loopback HOST_BIND and port")
    private_path(root, directory=True)
    root.mkdir(parents=True, exist_ok=True, mode=0o700)
    private_path(root / "identity", directory=True)
    for name in ("registration.json", "registration-request.json", "registration-response.json", "heartbeat-request.json",
                 "relay-token", "relay-routing-password", "device-trust.json", "pairing.lumina", "host-cert.der",
                 "relay.log", "pairing.log", "host.log", "host-state.json", "relay.db", "relay.db-shm", "relay.db-wal", "relay.key", "unused-devices.json",
                 "identity/host-cert.der", "identity/host-key.der", "demo.lock"):
        private_path(root / name)
    if action == "launch":
        descriptor = os.open(root / "demo.lock", os.O_RDWR | os.O_CREAT | getattr(os, "O_NOFOLLOW", 0), 0o600)
        try:
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            os.close(descriptor)
            raise DemoStateError("This demo folder is already in use; stop that demo or choose a different LUMINA_DEMO_DIR") from None
        os.set_inheritable(descriptor, True)
        environment = dict(os.environ, LUMINA_DEMO_LOCK_FD=str(descriptor))
        script = Path(__file__).with_name("demo-relay.sh")
        os.execvpe("bash", ["bash", str(script), "--private-state-locked"], environment)
    descriptor = int(os.environ.get("LUMINA_DEMO_LOCK_FD", "-1"))
    lock = os.fstat(descriptor)
    expected_lock = (root / "demo.lock").stat()
    if descriptor < 3 or (lock.st_dev, lock.st_ino) != (expected_lock.st_dev, expected_lock.st_ino):
        raise DemoStateError("Start the demo with scripts/demo-relay.sh")
    registration = json.loads(text(root / "registration.json")) if (root / "registration.json").exists() else None
    if registration and (registration.get("relay") != relay or not re.fullmatch(r"[0-9]{9}", registration.get("deviceId", ""))):
        raise DemoStateError("Use the retained relay origin or choose a new demo folder")
    if action == "prepare":
        if (root / "pairing.lumina").exists():
            if not registration:
                raise DemoStateError("The retained invitation has no registration; existing files were retained")
            check_pairing(root, relay, bind, registration["deviceId"])
        elif any((root / name).exists() for name in ("identity", "device-trust.json")):
            raise DemoStateError("Retained host identity or trust has no invitation; restore it or use a new demo folder")
        request = {"name": "Lumina relay demo", "platform": platform.lower()}
        if registration:
            request.update(deviceId=registration["deviceId"], token=secret(text(root / "relay-token").strip()))
        write_private(root / "registration-request.json", json.dumps(request) + "\n")
    elif action == "registration":
        response = json.loads(text(root / "registration-response.json"))
        device_id = response.get("deviceId")
        if not isinstance(device_id, str) or not re.fullmatch(r"[0-9]{9}", device_id):
            raise DemoStateError("The relay returned invalid registration data")
        token = secret(response.get("token"))
        if registration:
            if device_id != registration["deviceId"] or token != text(root / "relay-token").strip() or response.get("password"):
                raise DemoStateError("Relay registration changed; existing identity and credentials were retained")
            secret(text(root / "relay-routing-password").strip(), 512)
        else:
            password = secret(response.get("password"), 512)
            write_private(root / "relay-token", token + "\n")
            write_private(root / "relay-routing-password", password + "\n")
            write_private(root / "registration.json", json.dumps({"relay": relay, "deviceId": device_id}) + "\n")
        write_private(root / "heartbeat-request.json", json.dumps({"deviceId": device_id, "token": token}) + "\n")
        print(device_id)
    elif action == "pairing":
        if not registration:
            raise DemoStateError("The demo registration is missing")
        for name in ("pairing.lumina", "device-trust.json", "identity/host-cert.der", "identity/host-key.der"):
            private_path(root / name)
            if not (root / name).is_file():
                raise DemoStateError("The host did not create a complete private invitation")
        check_pairing(root, relay, bind, registration["deviceId"])
    elif action == "prepare-host":
        # A prior process's readiness never proves that this launch succeeded.
        (root / "host-state.json").unlink(missing_ok=True)
    elif action == "ready":
        path = root / "host-state.json"
        if not path.exists():
            return 3
        document = json.loads(text(path))
        expected_pid = int(os.environ.get("LUMINA_DEMO_HOST_PID", "-1"))
        if (expected_pid < 1 or type(document.get("pid")) is not int or document["pid"] != expected_pid
                or document.get("port") != int(bind.rsplit(":", 1)[1])
                or document.get("serviceRunning") is not True or document.get("controlReady") is not True):
            print("The demo host did not publish matching listener readiness. Check its private host.log.", file=sys.stderr)
            return 2
        if document.get("videoState") == "failed":
            # The host's detailed failure reason stays in the private log.
            print("The demo host could not start video. Check its private host.log.", file=sys.stderr)
            return 2
        return 0 if document.get("videoState") in ("initializing", "ready") else 3
    else:
        raise DemoStateError("Unknown demo state operation")


if __name__ == "__main__":
    try:
        sys.exit(run(*sys.argv[1:]) or 0)
    except DemoStateError as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        # Child output or a JSON parse failure may contain secrets. Report only
        # our own diagnostics, never the parser exception or response body.
        print("The private demo state could not be used. Check its permissions and retained identity, or choose a new LUMINA_DEMO_DIR.", file=sys.stderr)
        sys.exit(1)
