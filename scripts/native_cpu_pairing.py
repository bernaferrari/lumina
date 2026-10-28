"""Explicit first-device invitation creation; retained trust is never replaced."""
import base64
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
from urllib.parse import parse_qsl, urlencode, urlsplit


class PairingError(ValueError):
    """A safe enrollment diagnostic, with no credentials or child output."""


def pairing_endpoint(address, port):
    try:
        host, supplied_port = address.rsplit(":", 1)
        if not supplied_port.isascii() or not supplied_port.isdigit() or int(supplied_port) != port:
            raise ValueError("Port mismatch")
        bracketed = host.startswith("[") and host.endswith("]")
        if ":" in host and not bracketed:
            raise ValueError("IPv6 requires brackets")
        plain = host[1:-1] if bracketed else host
        try:
            numeric = ipaddress.ip_address(plain)
        except ValueError:
            name = plain.lower().removesuffix(".")
            if bracketed or len(name) > 253 or name == "localhost" or name.startswith("localhost.") or name.endswith(".localhost") or name in ("ip6-localhost", "ip6-loopback") or re.fullmatch(r"0x[0-9a-f]+", name) or not re.search(r"[a-z]", name):
                raise ValueError("Invalid hostname")
            if not all(re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label) for label in name.split(".")):
                raise ValueError("Invalid hostname")
            return f"{name}:{port}"
        route = numeric.ipv4_mapped if numeric.version == 6 and numeric.ipv4_mapped else numeric
        if route.is_loopback or route.is_unspecified or route.is_multicast or route == ipaddress.ip_address("255.255.255.255"):
            raise ValueError("Not a remote endpoint")
        return f"[{numeric}]:{port}" if numeric.version == 6 else f"{numeric}:{port}"
    except (AttributeError, ValueError) as error:
        raise PairingError("Use this computer's LAN/Tailscale IP or hostname and the listening port; loopback and wildcard addresses cannot be shared") from error


def require_private_parent(parent):
    if parent.exists() and (not parent.is_dir() or parent.stat().st_mode & 0o077 or parent.stat().st_uid != os.getuid()):
        raise PairingError("Choose an invitation folder owned by you with private permissions (0700)")


class FirstInvitation:
    def __init__(self, state, unit, address, port, output, viewer_name, app_launch):
        if os.path.lexists(state) or os.path.lexists(unit):
            raise PairingError("This computer already has retained setup; update without pairing options to preserve its identity and device trust")
        self.address = pairing_endpoint(address, port)
        self.viewer_name = viewer_name or "Paired device"
        if not 1 <= len(self.viewer_name.encode()) <= 128 or any(ord(c) < 32 or ord(c) == 127 for c in self.viewer_name):
            raise PairingError("Use a device name between 1 and 128 bytes with no control characters")
        self.state = state
        self.output = (output.expanduser().absolute() if output else state / "pairing.txt")
        if os.path.lexists(self.output):
            raise PairingError("The invitation file already exists; choose a new private file")
        require_private_parent(self.output.parent)
        self.permissions = ["view", "input", "clipboard", "file_transfer"] + (["app_launch"] if app_launch else [])
        self.app_launch = app_launch
        self.device_id = "viewer-" + secrets.token_hex(16)
        self.staged_output = state / "first-invitation.tmp"
        self.created = self.published = False
        self.profile = None
        self.fingerprint = None

    def create(self, source):
        # Exclusive creation makes the cleanup authority unambiguous. This
        # method never edits or regenerates an existing host identity/store.
        self.state.mkdir(mode=0o700)
        self.created = True
        self.state.chmod(0o700)
        identity = self.state / "identity"
        identity.mkdir(mode=0o700)
        identity.chmod(0o700)
        arguments = [str(source / "lumina-cpu-launch"), str(source / "lumina-host-agent"),
                     "--identity-dir", str(identity), "--trust-store", str(self.state / "trust.json"),
                     "--pairing-device-id", self.device_id, f"--pairing-device-name={self.viewer_name}",
                     "--advertise-address", self.address, "--host-name", "Lumina Native",
                     "--export-pairing", str(self.staged_output), "--no-nearby", "--on-disconnect", "none"]
        if self.app_launch:
            arguments.append("--allow-app-launch")
        try:
            subprocess.run(arguments, capture_output=True, check=True, timeout=15)
            if self.staged_output.stat().st_size > 65536:
                raise ValueError("Oversized invitation")
            self.profile = self.staged_output.read_bytes()
            certificate = (identity / "host-cert.der").read_bytes()
            self._validate_exported_profile(certificate)
            # The host owns encrypted trust and both invitation decoders. Bind
            # the exported credential to its retained grant as well as checking
            # the installer-requested identity, destination and scopes below.
            subprocess.run([str(source / "lumina-cpu-launch"), str(source / "lumina-host-agent"),
                            "--identity-dir", str(identity), "--trust-store", str(self.state / "trust.json"),
                            "--check-pairing", str(self.staged_output), "--no-nearby", "--on-disconnect", "none"],
                           capture_output=True, check=True, timeout=15)
            for path in self.state.rglob("*"):
                if path.is_symlink():
                    raise ValueError("Unexpected authority symlink")
                path.chmod(0o700 if path.is_dir() else 0o600)
            self.fingerprint = hashlib.sha256(certificate).hexdigest().upper()
        except (OSError, ValueError, TypeError, KeyError, subprocess.SubprocessError) as error:
            raise PairingError("Could not create a valid first-device invitation; no invitation was published") from error

    def _validate_exported_profile(self, certificate):
        raw = self.profile.decode().strip()
        if any(ord(character) < 32 or ord(character) == 127 for character in raw) or "#" in raw:
            raise ValueError("Invalid invitation")
        invitation = urlsplit(raw)
        if invitation.scheme != "lumina" or invitation.netloc not in ("host", "pair") or invitation.path or invitation.fragment:
            raise ValueError("Invalid invitation")
        pairs = parse_qsl(invitation.query, keep_blank_values=True, strict_parsing=True,
                          encoding="utf-8", errors="strict", max_num_fields=6)
        if len({key for key, _ in pairs}) != len(pairs) or urlencode(pairs) != invitation.query:
            raise ValueError("Invalid invitation fields or encoding")
        data = dict(pairs)
        if invitation.netloc == "pair":
            # Current direct exports carry a SHA-256 certificate pin rather
            # than the certificate, and intentionally omit the viewer label.
            if set(data) != {"n", "a", "f", "c", "d", "p"}:
                raise ValueError("Invalid compact invitation")
            fingerprint = base64.urlsafe_b64encode(hashlib.sha256(certificate).digest()).decode().rstrip("=")
            if not secrets.compare_digest(data["f"], fingerprint):
                raise ValueError("Unexpected invitation certificate")
            payload = {"name": data["n"], "address": data["a"], "credential": data["c"],
                       "deviceId": data["d"], "permissions": data["p"].split(",")}
        else:
            if set(data) != {"data"} or not re.fullmatch(r"[A-Za-z0-9_-]+", data["data"]):
                raise ValueError("Invalid legacy invitation")
            encoded = data["data"]
            def unique_fields(fields):
                result = {}
                for key, value in fields:
                    if key in result:
                        raise ValueError("Duplicate invitation field")
                    result[key] = value
                return result
            payload = json.loads(base64.b64decode(encoded + "=" * (-len(encoded) % 4),
                                                 altchars=b"-_", validate=True),
                                 object_pairs_hook=unique_fields)
            if type(payload) is not dict or set(payload) != {"version", "name", "address", "certificate", "credential", "deviceId", "deviceName", "permissions"}:
                raise ValueError("Invalid legacy invitation fields")
            if type(payload["version"]) is not int or payload["version"] != 1 or payload["deviceName"] != self.viewer_name:
                raise ValueError("Unexpected invitation identity")
            if payload["certificate"] != base64.b64encode(certificate).decode():
                raise ValueError("Unexpected invitation certificate")
        if payload["name"] != "Lumina Native" or payload["address"] != self.address or payload["deviceId"] != self.device_id:
            raise ValueError("Unexpected invitation identity")
        credential = payload["credential"]
        if (payload["permissions"] != self.permissions or not isinstance(credential, str)
                or not 1 <= len(credential.encode()) <= 512 or credential != credential.strip()
                or any(ord(character) < 32 or ord(character) == 127 for character in credential)):
            raise ValueError("Unexpected invitation credential or permissions")

    def publish(self):
        require_private_parent(self.output.parent)
        self.output.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        require_private_parent(self.output.parent)
        try:
            # No replace/rename over a preexisting invitation or symlink.
            descriptor = os.open(self.output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            self.published = True
            with os.fdopen(descriptor, "wb") as file:
                file.write(self.profile)
                file.flush()
                os.fsync(file.fileno())
        except OSError as error:
            raise PairingError("Could not save the private invitation; existing files were retained") from error

    def rollback(self):
        if self.published:
            self.output.unlink(missing_ok=True)
            self.published = False
        if self.created:
            shutil.rmtree(self.state)
            self.created = False

    def finish(self):
        self.staged_output.unlink(missing_ok=True)

    def describe(self):
        fingerprint = " ".join(self.fingerprint[i:i + 4] for i in range(0, len(self.fingerprint), 4))
        return (f"Private invitation: {self.output}\nCertificate fingerprint: {fingerprint}\n"
                "This device can view and control the screen, use the clipboard and transfer files."
                + (" App launch was explicitly enabled." if self.app_launch else "")
                + "\nTransfer the invitation privately, then review the computer identity and permissions in Lumina before adding it.")
