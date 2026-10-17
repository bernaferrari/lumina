#!/usr/bin/env bash
# Prove the protected pairing profile authenticates host + local gateway
# and advertise e2ee_mode=gateway-native-fs over WebSocket.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

HOST_BIND="${HOST_BIND:-127.0.0.1:14433}"
WS_BIND="${WS_BIND:-127.0.0.1:18090}"
SMOKE_DIR="$(mktemp -d "${TMPDIR:-/tmp}/lumina-gateway-pairing.XXXXXX")"
LUMINA_SHARING_DIR="$SMOKE_DIR"
CERT_PATH="$SMOKE_DIR/host-cert.der"
HOST_PID=""
GW_PID=""
cleanup() {
  [[ -n "${GW_PID}" ]] && kill "$GW_PID" 2>/dev/null || true
  [[ -n "${HOST_PID}" ]] && kill "$HOST_PID" 2>/dev/null || true
  rm -rf "$SMOKE_DIR"
}
trap cleanup EXIT INT TERM

WS_HOST="${WS_BIND%:*}"
WS_PORT="${WS_BIND##*:}"

echo "==> Build host + gateway"
HOST_FEATURES=()
case "$(uname -s)" in
  Darwin) HOST_FEATURES=(--features macos-hw) ;;
  Linux) HOST_FEATURES=(--features linux-software-h264) ;;
esac
cargo build --locked -j2 -p lumina-host-agent -p lumina-web-gateway "${HOST_FEATURES[@]}" --manifest-path rust/Cargo.toml

HOST_BIN="rust/target/debug/lumina-host-agent"
GATEWAY_BIN="rust/target/debug/lumina-web-gateway"

HOST_COMMAND=("$HOST_BIN")
if [[ "$(uname -s)" == Linux ]]; then
  ./scripts/build-native-cpu-host.sh
  HOST_COMMAND=("${LUMINA_CPU_STAGE:-$ROOT/build/native-cpu}/lumina-cpu-launch" "${LUMINA_CPU_STAGE:-$ROOT/build/native-cpu}/lumina-host-agent" --codec h264 --encoder cpu)
fi
source "$ROOT/scripts/prepare-host-pairing.sh"
prepare_host_pairing
wait_file() {
  local path="$1" label="$2" tries="${3:-40}"
  local i
  for i in $(seq 1 "$tries"); do
    if [[ -f "$path" && -s "$path" ]]; then
      echo "    $label ready ($path)"
      return 0
    fi
    sleep 0.25
  done
  echo "FAIL: timed out waiting for $label ($path)"
  return 1
}

wait_tcp() {
  local host="$1" port="$2" label="$3" tries="${4:-40}"
  local i
  for i in $(seq 1 "$tries"); do
    if python3 -c "import socket; s=socket.create_connection(('$host',$port),timeout=0.3); s.close()" 2>/dev/null; then
      echo "    $label ready on ${host}:${port}"
      return 0
    fi
    sleep 0.25
  done
  echo "FAIL: timed out waiting for $label on ${host}:${port}"
  return 1
}

echo "==> Start paired host on ${HOST_BIND}"
RUST_LOG=info "${HOST_COMMAND[@]}" "${HOST_AUTH[@]}" --bind "$HOST_BIND" --fps 15 --bitrate-kbps 2000 &
HOST_PID=$!
wait_file "$CERT_PATH" "host cert" 40
if ! kill -0 "$HOST_PID" 2>/dev/null; then
  echo "FAIL: host agent exited early"
  exit 1
fi

echo "==> Start privately paired gateway on ${WS_BIND}"
# The gateway always requires an access token; pass it via the environment
# (never argv) and authenticate with it as the probe's first message.
GATEWAY_TOKEN="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
LUMINA_GATEWAY_ACCESS_TOKEN="$GATEWAY_TOKEN" RUST_LOG=info "$GATEWAY_BIN" --pairing-file "$PAIRING_FILE" --ws-bind "$WS_BIND" &
GW_PID=$!
wait_tcp 127.0.0.1 "$WS_PORT" "web gateway" 40

echo "==> WebSocket probe for e2ee_mode=gateway-native-fs"
WS_HOST="$WS_HOST" WS_PORT="$WS_PORT" GATEWAY_TOKEN="$GATEWAY_TOKEN" python3 - <<'PY'
import base64, json, os, socket, struct, sys, time

host = os.environ.get("WS_HOST", "127.0.0.1")
port = int(os.environ.get("WS_PORT", "18090"))
token = os.environ["GATEWAY_TOKEN"]

class WsClient:
    def __init__(self, sock, initial=b""):
        self.sock = sock
        self.buf = initial

    def _recv_more(self, timeout):
        self.sock.settimeout(timeout)
        chunk = self.sock.recv(4096)
        if not chunk:
            return False
        self.buf += chunk
        return True

    def send_text(self, text):
        payload = text.encode("utf-8")
        mask = os.urandom(4)
        if len(payload) < 126:
            header = struct.pack("!BB", 0x81, 0x80 | len(payload))
        else:
            header = struct.pack("!BBH", 0x81, 0x80 | 126, len(payload))
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.sock.sendall(header + mask + masked)

    def next_text(self, timeout=8.0):
        deadline = time.time() + timeout
        while time.time() < deadline:
            while len(self.buf) >= 2:
                b0, b1 = self.buf[0], self.buf[1]
                opcode = b0 & 0x0F
                masked = (b1 & 0x80) != 0
                length = b1 & 0x7F
                hdr = 2
                if length == 126:
                    if len(self.buf) < 4:
                        break
                    length = struct.unpack("!H", self.buf[2:4])[0]
                    hdr = 4
                elif length == 127:
                    if len(self.buf) < 10:
                        break
                    length = struct.unpack("!Q", self.buf[2:10])[0]
                    hdr = 10
                mask_len = 4 if masked else 0
                total = hdr + mask_len + length
                if len(self.buf) < total:
                    break
                payload = self.buf[hdr + mask_len : total]
                if masked:
                    mask = self.buf[hdr : hdr + 4]
                    payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
                self.buf = self.buf[total:]
                if opcode == 0x1:
                    return payload.decode("utf-8", errors="replace")
                if opcode == 0x8:
                    return None
            # need more bytes
            remaining = max(0.05, deadline - time.time())
            try:
                if not self._recv_more(remaining):
                    return None
            except socket.timeout:
                continue
        return None

key = base64.b64encode(os.urandom(16)).decode("ascii")
req = (
    f"GET / HTTP/1.1\r\n"
    f"Host: {host}:{port}\r\n"
    f"Upgrade: websocket\r\n"
    f"Connection: Upgrade\r\n"
    f"Sec-WebSocket-Key: {key}\r\n"
    f"Sec-WebSocket-Version: 13\r\n"
    f"\r\n"
).encode()

sock = socket.create_connection((host, port), timeout=3)
sock.sendall(req)
raw = b""
while b"\r\n\r\n" not in raw:
    raw += sock.recv(4096)
header, _, rest = raw.partition(b"\r\n\r\n")
if b"101" not in header.split(b"\r\n", 1)[0]:
    print("FAIL: websocket upgrade rejected:", header[:200])
    sys.exit(1)
print("PASS: websocket upgraded")

ws = WsClient(sock, rest)
ws.send_text(json.dumps({"type": "authenticate", "token": token}))
deadline = time.time() + 15
while time.time() < deadline:
    text = ws.next_text(timeout=3)
    if text is None:
        continue
    try:
        msg = json.loads(text)
    except json.JSONDecodeError:
        print("non-json:", text[:120])
        continue
    mode = msg.get("e2ee_mode")
    print("recv", msg.get("type"), mode)
    if msg.get("type") == "connected" and mode == "gateway-native-fs" and msg.get("video_codec") and msg.get("video_profile"):
        print("PASS: authenticated native session and negotiated video codec/profile")
        sock.close()
        sys.exit(0)

sock.close()
print("FAIL: never saw e2ee_mode=gateway-native-fs")
sys.exit(1)
PY

echo "gateway-fs-smoke OK"
