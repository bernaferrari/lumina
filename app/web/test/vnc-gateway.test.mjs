import test from "node:test";
import assert from "node:assert/strict";
import { validateVncEndpoint, GatewaySocket, gatewayFailureMessages } from "../src/vnc-gateway.js";

test("VNC endpoint validation accepts valid hosts and defaults only an empty port", () => {
  assert.deepEqual(validateVncEndpoint("office.local", ""), { ok: true, field: null, host: "office.local", port: 5900 });
  assert.deepEqual(validateVncEndpoint(" office.local ", " 5901 "), { ok: true, field: null, host: "office.local", port: 5901 });
  assert.equal(validateVncEndpoint("::1", "5900").ok, true);
});

test("VNC endpoint validation rejects blank or whitespace hosts", () => {
  for (const host of ["", "   ", "bad host", "evil\u0000host", "evil\nhost", "evil\u009fhost"]) {
    const result = validateVncEndpoint(host, "5900");
    assert.equal(result.ok, false, host);
    assert.equal(result.field, "host", host);
  }
});

test("VNC endpoint validation rejects malformed and out-of-range ports", () => {
  for (const port of ["0", "-1", "65536", "5900.5", "abc"]) {
    const result = validateVncEndpoint("office.local", port);
    assert.equal(result.ok, false, port);
    assert.equal(result.field, "port", port);
  }
  assert.equal(validateVncEndpoint("office.local", "1").ok, true);
  assert.equal(validateVncEndpoint("office.local", "65535").ok, true);
});

class FakeWebSocket {
  static CONNECTING = 0;
  static OPEN = 1;
  static CLOSING = 2;
  static CLOSED = 3;
  static instances = [];

  constructor(url) {
    this.url = url;
    this.readyState = FakeWebSocket.CONNECTING;
    this.sent = [];
    this.closeCalls = 0;
    FakeWebSocket.instances.push(this);
  }

  send(value) {
    this.sent.push(value);
  }

  close() {
    this.closeCalls += 1;
    this.readyState = FakeWebSocket.CLOSED;
  }
}

function installFakeWebSocket() {
  FakeWebSocket.instances = [];
  globalThis.WebSocket = FakeWebSocket;
}

const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

test("GatewaySocket times out a gateway that never sends vnc_ready", async () => {
  installFakeWebSocket();
  const socket = new GatewaySocket("wss://gateway.example", "office.local", 5900, "", 10);
  const closed = [];
  socket.onclose = (event) => closed.push(event);
  socket.open();
  const ws = FakeWebSocket.instances[0];

  await wait(40);

  assert.equal(socket.closeReason, "gateway connection timed out");
  assert.equal(socket.readyState, FakeWebSocket.CLOSED);
  assert.equal(socket._ws, null);
  assert.equal(closed.length, 1);
  assert.equal(closed[0].reason, "gateway connection timed out");
  assert.equal(ws.closeCalls, 1);
  assert.equal(ws.onopen, null);
  assert.equal(ws.onmessage, null);
  assert.equal(ws.onclose, null);
  assert.equal(ws.onerror, null);
  assert.match(gatewayFailureMessages.get("gateway connection timed out"), /timed out waiting/i);
});

test("GatewaySocket cancels its connect timer when vnc_ready arrives", async () => {
  installFakeWebSocket();
  const socket = new GatewaySocket("wss://gateway.example", "office.local", 5900, "", 15);
  let opened = 0;
  let closed = 0;
  socket.onopen = () => { opened += 1; };
  socket.onclose = () => { closed += 1; };
  socket.open();
  const ws = FakeWebSocket.instances[0];

  ws.onmessage({ data: JSON.stringify({ type: "vnc_ready" }) });
  await wait(45);

  assert.equal(opened, 1);
  assert.equal(closed, 0);
  assert.equal(socket.readyState, FakeWebSocket.OPEN);
  assert.equal(ws.closeCalls, 0);
  assert.equal(socket.closeReason, "");
});

test("GatewaySocket close detaches handlers and a stale close cannot clobber a replacement", () => {
  installFakeWebSocket();
  const socket = new GatewaySocket("wss://gateway.example", "office.local", 5900, "", 1000);
  socket.open();
  const first = FakeWebSocket.instances[0];
  const staleClose = first.onclose;

  socket.close();

  assert.equal(first.closeCalls, 1);
  assert.equal(first.onopen, null);
  assert.equal(first.onmessage, null);
  assert.equal(first.onclose, null);
  assert.equal(first.onerror, null);
  assert.equal(socket._ws, null);
  assert.equal(socket.readyState, FakeWebSocket.CLOSED);

  socket.open();
  const replacement = FakeWebSocket.instances[1];
  staleClose?.({ reason: "stale socket close" });

  assert.equal(socket._ws, replacement);
  assert.equal(socket.readyState, FakeWebSocket.CONNECTING);
  assert.equal(socket.closeReason, "");
  socket.close();
});
