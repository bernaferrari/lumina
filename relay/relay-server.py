#!/usr/bin/env python3
"""Self-host relay for LuminaFlex — web viewer + signaling API."""

from __future__ import annotations

from collections import defaultdict
from http.server import BaseHTTPRequestHandler, HTTPServer
import base64
import binascii
import hashlib
import hmac
import json
import mimetypes
import os
import random
import secrets
import string
import time
import uuid
from pathlib import Path
from threading import Lock

PORT = int(os.environ.get("RELAY_PORT", "8080"))
ROOT = Path(__file__).resolve().parents[1]
WEB_ROOT = Path(os.environ.get("LUMINA_WEB_ROOT", ROOT / "app" / "web"))
DEVICES_FILE = Path(__file__).resolve().parent / "devices.json"
ONLINE_TIMEOUT_SEC = 90
RATE_WINDOW_SEC = 60
RATE_MAX_DEFAULT = 60
RATE_MAX_CONNECT = 8

HOSTS: dict[str, str] = {}
SESSIONS: dict[str, str] = {}
SESSION_TOKENS: dict[str, str] = {}
WEBRTC_SIGNALS: dict[str, dict] = {}
DEVICES: dict[str, dict] = {}
_devices_lock = Lock()
_rate_lock = Lock()
_rate_hits: dict[str, list[float]] = defaultdict(list)

SPA_FALLBACK = {"/"}


def _ice_servers() -> list[dict]:
    """STUN/TURN from env — set TURN_URL (+ TURN_USERNAME/TURN_CREDENTIAL) for WAN NAT traversal."""
    servers: list[dict] = []
    stun = os.environ.get("STUN_URL", "stun:stun.l.google.com:19302").strip()
    if stun:
        servers.append({"urls": [stun]})
    turn = os.environ.get("TURN_URL", "").strip()
    if turn:
        entry: dict = {"urls": [turn]}
        user = os.environ.get("TURN_USERNAME", "").strip()
        cred = os.environ.get("TURN_CREDENTIAL", "").strip()
        if user:
            entry["username"] = user
        if cred:
            entry["credential"] = cred
        servers.append(entry)
    return servers


def _relay_endpoint(handler: BaseHTTPRequestHandler) -> str:
    host = handler.headers.get("Host", f"localhost:{PORT}")
    return f"http://{host}"


def _hash_password(plain: str) -> str:
    salt = os.urandom(16)
    digest = hashlib.scrypt(
        plain.encode("utf-8"),
        salt=salt,
        n=2**14,
        r=8,
        p=1,
        dklen=32,
    )
    return "scrypt$" + base64.b64encode(salt).decode() + "$" + base64.b64encode(digest).decode()


def _verify_password(plain: str, stored: str) -> bool:
    if stored.startswith("scrypt$"):
        try:
            _, salt_b64, digest_b64 = stored.split("$", 2)
            salt = base64.b64decode(salt_b64.encode())
            expected = base64.b64decode(digest_b64.encode())
            actual = hashlib.scrypt(
                plain.encode("utf-8"),
                salt=salt,
                n=2**14,
                r=8,
                p=1,
                dklen=32,
            )
            return hmac.compare_digest(actual, expected)
        except (ValueError, binascii.Error):
            return False
    return hmac.compare_digest(plain, stored)


def _migrate_device_passwords() -> None:
    changed = False
    for device in DEVICES.values():
        plain = device.pop("password", None)
        if plain and "password_hash" not in device:
            device["password_hash"] = _hash_password(str(plain))
            changed = True
    if changed:
        _save_devices()


def _generate_device_id() -> str:
    while True:
        device_id = "".join(str(random.randint(0, 9)) for _ in range(9))
        if device_id not in DEVICES:
            return device_id


def _generate_password() -> str:
    alphabet = string.ascii_letters + string.digits
    return "".join(secrets.choice(alphabet) for _ in range(12))


def _load_devices() -> None:
    global DEVICES
    if not DEVICES_FILE.exists():
        DEVICES = {}
        return
    try:
        raw = json.loads(DEVICES_FILE.read_text())
        DEVICES = raw if isinstance(raw, dict) else {}
    except (json.JSONDecodeError, OSError):
        DEVICES = {}
    _migrate_device_passwords()


def _save_devices() -> None:
    DEVICES_FILE.parent.mkdir(parents=True, exist_ok=True)
    tmp = DEVICES_FILE.with_suffix(".json.tmp")
    payload = {
        device_id: {
            key: value
            for key, value in device.items()
            if key not in {"password"}
        }
        for device_id, device in DEVICES.items()
    }
    tmp.write_text(json.dumps(payload, indent=2, sort_keys=True))
    tmp.replace(DEVICES_FILE)


def _device_online(device: dict) -> bool:
    return (time.time() - device.get("lastSeen", 0)) < ONLINE_TIMEOUT_SEC


def _pending_session_for_device(device_id: str) -> str | None:
    for session_id, registered_device in SESSIONS.items():
        if registered_device == device_id:
            return session_id
    return None


def _public_device(device_id: str, device: dict) -> dict:
    return {
        "id": device_id,
        "name": device.get("name", device_id),
        "platform": device.get("platform", "unknown"),
        "lastSeen": device.get("lastSeen", 0),
        "online": _device_online(device),
    }


def _rate_limit(ip: str, *, max_requests: int = RATE_MAX_DEFAULT) -> bool:
    now = time.time()
    with _rate_lock:
        hits = [stamp for stamp in _rate_hits[ip] if now - stamp < RATE_WINDOW_SEC]
        if len(hits) >= max_requests:
            _rate_hits[ip] = hits
            return False
        hits.append(now)
        _rate_hits[ip] = hits
        return True


def _validate_session_token(session_id: str, token: str | None) -> bool:
    if not session_id or not token:
        return False
    expected = SESSION_TOKENS.get(session_id)
    return expected is not None and hmac.compare_digest(expected, token)


class RelayHandler(BaseHTTPRequestHandler):
    def _client_ip(self) -> str:
        return self.client_address[0]

    def _reject_rate_limited(self, *, max_requests: int = RATE_MAX_DEFAULT) -> bool:
        if _rate_limit(self._client_ip(), max_requests=max_requests):
            return False
        self._json_response(429, {"error": "rate limit exceeded"})
        return True

    def _json_response(self, code: int, body: dict) -> None:
        payload = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def _read_json_body(self) -> dict | None:
        length = int(self.headers.get("Content-Length", 0))
        raw = self.rfile.read(length) if length else b"{}"
        try:
            data = json.loads(raw)
            return data if isinstance(data, dict) else {}
        except json.JSONDecodeError:
            self._json_response(400, {"error": "invalid json"})
            return None

    def _serve_static(self, relative: str) -> None:
        safe = Path(relative.lstrip("/"))
        if ".." in safe.parts:
            self.send_error(403)
            return
        target = WEB_ROOT / safe
        if target.is_dir():
            target = target / "index.html"
        if not target.exists() or not target.is_file():
            if relative in SPA_FALLBACK or relative == "index.html":
                target = WEB_ROOT / "index.html"
            else:
                self.send_error(404)
                return
        data = target.read_bytes()
        mime, _ = mimetypes.guess_type(str(target))
        if target.suffix == ".webmanifest":
            mime = "application/manifest+json"
        self.send_response(200)
        self.send_header("Content-Type", mime or "application/octet-stream")
        self.send_header("Content-Length", str(len(data)))
        cache = "no-cache" if target.suffix in {".html", ".js", ".css", ".webmanifest"} else "public, max-age=86400"
        self.send_header("Cache-Control", cache)
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self) -> None:
        if self._reject_rate_limited():
            return

        path = self.path.split("?", 1)[0]

        if path == "/health":
            self._json_response(200, {"ok": True, "web_root": str(WEB_ROOT)})
            return

        if path == "/v1/webrtc/signal":
            params = self.path.split("?", 1)
            query: dict[str, str] = {}
            if len(params) == 2:
                for part in params[1].split("&"):
                    if "=" in part:
                        key, value = part.split("=", 1)
                        query[key] = value
            session_id = query.get("sessionId", "")
            token = query.get("token", "")
            role = query.get("role", "")
            if not _validate_session_token(session_id, token):
                self._json_response(401, {"error": "invalid session token"})
                return
            room = WEBRTC_SIGNALS.get(session_id, {})
            if role == "offer":
                payload = room.get("offer")
            elif role == "answer":
                payload = room.get("answer")
            elif role == "ice":
                payload = {"candidates": room.get("ice", [])}
            else:
                payload = None
            if payload is None:
                self._json_response(404, {"error": "signal not found"})
                return
            self._json_response(200, payload)
            return

        if path == "/v1/devices":
            with _devices_lock:
                devices = [
                    _public_device(device_id, device)
                    for device_id, device in DEVICES.items()
                    if _device_online(device)
                ]
            self._json_response(200, {"devices": devices})
            return

        if path == "/v1/devices/pending":
            params = self.path.split("?", 1)
            query = {}
            if len(params) == 2:
                for part in params[1].split("&"):
                    if "=" in part:
                        key, value = part.split("=", 1)
                        query[key] = value
            device_id = str(query.get("deviceId", "")).strip()
            token = str(query.get("token", "")).strip()
            if not device_id or not token:
                self._json_response(400, {"error": "deviceId and token required"})
                return
            with _devices_lock:
                device = DEVICES.get(device_id)
                if device is None or device.get("token") != token:
                    self._json_response(401, {"error": "invalid device token"})
                    return
                host_cert_b64 = device.get("host_cert_b64")
                session_id = _pending_session_for_device(device_id)
            if session_id is None:
                self._json_response(404, {"error": "no pending session"})
                return
            session_token = SESSION_TOKENS.get(session_id)
            if not session_token:
                self._json_response(404, {"error": "session expired"})
                return
            self._json_response(
                200,
                {
                    "sessionId": session_id,
                    "sessionToken": session_token,
                    "relayEndpoint": _relay_endpoint(self),
                    "hostCertB64": host_cert_b64,
                },
            )
            return

        if path == "/":
            self._serve_static("index.html")
            return

        self._serve_static(path.lstrip("/"))

    def do_POST(self) -> None:
        path = self.path.split("?", 1)[0]
        max_requests = RATE_MAX_CONNECT if path == "/v1/devices/connect" else RATE_MAX_DEFAULT
        if self._reject_rate_limited(max_requests=max_requests):
            return

        data = self._read_json_body()
        if data is None:
            return

        if path == "/v1/devices/register":
            name = data.get("name") or "Lumina device"
            platform = data.get("platform") or "unknown"
            requested_id = data.get("deviceId")
            host_cert_b64 = str(data.get("hostCertB64", "")).strip() or None
            generated_password: str | None = None

            with _devices_lock:
                if requested_id and requested_id in DEVICES:
                    device_id = requested_id
                    device = DEVICES[device_id]
                    device["name"] = name
                    device["platform"] = platform
                    device["lastSeen"] = time.time()
                    if host_cert_b64:
                        device["host_cert_b64"] = host_cert_b64
                else:
                    device_id = _generate_device_id()
                    generated_password = _generate_password()
                    token = str(uuid.uuid4())
                    entry = {
                        "password_hash": _hash_password(generated_password),
                        "token": token,
                        "name": name,
                        "platform": platform,
                        "lastSeen": time.time(),
                    }
                    if host_cert_b64:
                        entry["host_cert_b64"] = host_cert_b64
                    DEVICES[device_id] = entry
                device = DEVICES[device_id]
                _save_devices()

            response_password = generated_password or ""
            self._json_response(
                200,
                {
                    "deviceId": device_id,
                    "password": response_password,
                    "token": device["token"],
                    "name": device["name"],
                },
            )
            return

        if path == "/v1/devices/connect":
            device_id = str(data.get("deviceId", "")).strip()
            password = str(data.get("password", "")).strip()
            if not device_id or not password:
                self._json_response(400, {"error": "deviceId and password required"})
                return

            with _devices_lock:
                device = DEVICES.get(device_id)
                stored = device.get("password_hash") if device else None
                if device is None or stored is None or not _verify_password(password, stored):
                    self._json_response(401, {"error": "invalid device credentials"})
                    return
                if not _device_online(device):
                    self._json_response(404, {"error": "device offline"})
                    return

                session_id = str(uuid.uuid4())
                token = str(uuid.uuid4())
                SESSIONS[session_id] = device_id
                SESSION_TOKENS[session_id] = token

            host_cert_b64 = device.get("host_cert_b64") if device else None
            self._json_response(
                200,
                {
                    "sessionId": session_id,
                    "token": token,
                    "relayEndpoint": _relay_endpoint(self),
                    "hostCertB64": host_cert_b64,
                    "iceServers": _ice_servers(),
                },
            )
            return

        if path == "/v1/devices/heartbeat":
            device_id = str(data.get("deviceId", "")).strip()
            token = str(data.get("token", "")).strip()
            if not device_id or not token:
                self._json_response(400, {"error": "deviceId and token required"})
                return

            with _devices_lock:
                device = DEVICES.get(device_id)
                if device is None or device.get("token") != token:
                    self._json_response(401, {"error": "invalid device token"})
                    return
                device["lastSeen"] = time.time()
                _save_devices()

            self._json_response(200, {"ok": True, "lastSeen": device["lastSeen"]})
            return

        if path == "/v1/hosts/register":
            host_id = data.get("hostId", str(uuid.uuid4()))
            token = str(uuid.uuid4())
            HOSTS[host_id] = token
            self._json_response(200, {"sessionId": host_id, "token": token})
            return

        if path == "/v1/webrtc/signal":
            session_id = str(data.get("sessionId", "")).strip()
            token = str(data.get("token", "")).strip()
            role = str(data.get("role", "")).strip()
            if not session_id or not role:
                self._json_response(400, {"error": "sessionId and role required"})
                return
            if not _validate_session_token(session_id, token):
                self._json_response(401, {"error": "invalid session token"})
                return
            room = WEBRTC_SIGNALS.setdefault(session_id, {"ice": []})
            if role in {"offer", "answer"}:
                room[role] = {
                    "sessionId": session_id,
                    "role": role,
                    "sdp": data.get("sdp"),
                }
            elif role == "ice" and data.get("candidate"):
                room.setdefault("ice", []).append(
                    {
                        "candidate": data.get("candidate"),
                        "sdpMid": data.get("sdpMid"),
                        "sdpMLineIndex": data.get("sdpMLineIndex"),
                    }
                )
            self._json_response(200, {"ok": True})
            return

        if path == "/v1/sessions":
            host_id = data.get("hostId", "unknown")
            session_id = str(uuid.uuid4())
            token = str(uuid.uuid4())
            SESSIONS[session_id] = host_id
            SESSION_TOKENS[session_id] = token
            self._json_response(200, {"sessionId": session_id, "token": token})
            return

        self._json_response(404, {"error": "not found"})

    def log_message(self, format, *args) -> None:
        print(f"[relay] {self.address_string()} {format % args}")


if __name__ == "__main__":
    _load_devices()
    server = HTTPServer(("0.0.0.0", PORT), RelayHandler)
    print(f"LuminaFlex relay + web UI on http://0.0.0.0:{PORT} (static: {WEB_ROOT})")
    print(f"Device registry: {DEVICES_FILE} ({len(DEVICES)} devices loaded)")
    server.serve_forever()