#!/usr/bin/env python3
"""Minimal self-host relay for LuminaFlex — serves the web viewer + signaling API."""

from http.server import HTTPServer, BaseHTTPRequestHandler
import json
import mimetypes
import os
import random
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

HOSTS: dict[str, str] = {}
SESSIONS: dict[str, str] = {}
WEBRTC_SIGNALS: dict[str, dict] = {}
DEVICES: dict[str, dict] = {}
_devices_lock = Lock()

# SPA shell routes that should return index.html when missing
SPA_FALLBACK = {"/"}


def _relay_endpoint(handler: BaseHTTPRequestHandler) -> str:
    host = handler.headers.get("Host", f"localhost:{PORT}")
    return f"http://{host}"


def _generate_device_id() -> str:
    while True:
        device_id = "".join(str(random.randint(0, 9)) for _ in range(9))
        if device_id not in DEVICES:
            return device_id


def _generate_password() -> str:
    alphabet = string.ascii_letters + string.digits
    return "".join(random.choice(alphabet) for _ in range(6))


def _load_devices():
    global DEVICES
    if not DEVICES_FILE.exists():
        DEVICES = {}
        return
    try:
        raw = json.loads(DEVICES_FILE.read_text())
        if isinstance(raw, dict):
            DEVICES = raw
        else:
            DEVICES = {}
    except (json.JSONDecodeError, OSError):
        DEVICES = {}


def _save_devices():
    DEVICES_FILE.parent.mkdir(parents=True, exist_ok=True)
    tmp = DEVICES_FILE.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(DEVICES, indent=2, sort_keys=True))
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


class RelayHandler(BaseHTTPRequestHandler):
    def _json_response(self, code: int, body: dict):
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

    def _serve_static(self, relative: str):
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

    def do_GET(self):
        path = self.path.split("?", 1)[0]

        if path == "/health":
            self._json_response(200, {"ok": True, "web_root": str(WEB_ROOT)})
            return

        if path == "/v1/webrtc/signal":
            params = self.path.split("?", 1)
            query = {}
            if len(params) == 2:
                for part in params[1].split("&"):
                    if "=" in part:
                        key, value = part.split("=", 1)
                        query[key] = value
            session_id = query.get("sessionId", "")
            role = query.get("role", "")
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
                session_id = _pending_session_for_device(device_id)
            if session_id is None:
                self._json_response(404, {"error": "no pending session"})
                return
            self._json_response(
                200,
                {
                    "sessionId": session_id,
                    "relayEndpoint": _relay_endpoint(self),
                },
            )
            return

        if path == "/":
            return self._serve_static("index.html")

        rel = path.lstrip("/")
        return self._serve_static(rel)

    def do_POST(self):
        path = self.path.split("?", 1)[0]
        data = self._read_json_body()
        if data is None:
            return

        if path == "/v1/devices/register":
            name = data.get("name") or "Lumina device"
            platform = data.get("platform") or "unknown"
            requested_id = data.get("deviceId")

            with _devices_lock:
                if requested_id and requested_id in DEVICES:
                    device_id = requested_id
                    device = DEVICES[device_id]
                    device["name"] = name
                    device["platform"] = platform
                    device["lastSeen"] = time.time()
                else:
                    device_id = _generate_device_id()
                    password = _generate_password()
                    token = str(uuid.uuid4())
                    DEVICES[device_id] = {
                        "password": password,
                        "token": token,
                        "name": name,
                        "platform": platform,
                        "lastSeen": time.time(),
                    }
                device = DEVICES[device_id]
                _save_devices()

            self._json_response(
                200,
                {
                    "deviceId": device_id,
                    "password": device["password"],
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
                if device is None or device.get("password") != password:
                    self._json_response(401, {"error": "invalid device credentials"})
                    return
                if not _device_online(device):
                    self._json_response(404, {"error": "device offline"})
                    return

                session_id = str(uuid.uuid4())
                token = str(uuid.uuid4())
                SESSIONS[session_id] = device_id

            self._json_response(
                200,
                {
                    "sessionId": session_id,
                    "token": token,
                    "relayEndpoint": _relay_endpoint(self),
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
            role = str(data.get("role", "")).strip()
            if not session_id or not role:
                self._json_response(400, {"error": "sessionId and role required"})
                return
            room = WEBRTC_SIGNALS.setdefault(session_id, {"ice": []})
            if role in {"offer", "answer"}:
                room[role] = {
                    "session_id": session_id,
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
            self._json_response(200, {"sessionId": session_id, "token": token})
            return

        self._json_response(404, {"error": "not found"})

    def log_message(self, format, *args):
        print(f"[relay] {self.address_string()} {format % args}")


if __name__ == "__main__":
    _load_devices()
    server = HTTPServer(("0.0.0.0", PORT), RelayHandler)
    print(f"LuminaFlex relay + web UI on http://0.0.0.0:{PORT} (static: {WEB_ROOT})")
    print(f"Device registry: {DEVICES_FILE} ({len(DEVICES)} devices loaded)")
    server.serve_forever()