import { test } from "node:test";
import assert from "node:assert/strict";
import { createSessionControl } from "../src/session-control.js";

function fixture(t, transport, connected = true) {
  const descriptor = Object.getOwnPropertyDescriptor(globalThis, "WebSocket");
  Object.defineProperty(globalThis, "WebSocket", { configurable: true, value: { OPEN: 1 } });
  t.after(() => descriptor ? Object.defineProperty(globalThis, "WebSocket", descriptor) : delete globalThis.WebSocket);
  let sends = 0;
  const endpoint = { readyState: 1, send() { sends++; }, sendControl() { sends++; return true; },
    async sendControlWithBackpressure(frame, active = () => true) { return active() && this.sendControl(frame); } };
  const state = { transport, connected, socket: endpoint, webrtc: endpoint, watchOnly: false };
  return { control: createSessionControl({ getState: () => state }), endpoint, state, sends: () => sends };
}

for (const transport of ["relay", "gateway"]) {
  test(`${transport} send failure during close becomes a false result, not a UI exception`, async t => {
    const f = fixture(t, transport);
    f.endpoint.send = f.endpoint.sendControl = () => { throw new Error("closed during send"); };
    f.endpoint.sendControlWithBackpressure = async () => { throw new Error("closed while draining"); };
    const buffer = new ArrayBuffer(0);
    assert.equal(f.control.sendControlFrame(buffer), false);
    assert.equal(f.control.sendInput("input"), false);
    assert.equal(await f.control.sendControlFrameDrained(buffer), false);
  });

  test(`${transport} cannot send user controls before the session is connected`, async t => {
    const f = fixture(t, transport, false);
    f.control.sendControlFrame(new ArrayBuffer(0));
    f.control.sendInput("input");
    await f.control.sendControlFrameDrained(new ArrayBuffer(0));
    assert.equal(f.sends(), 0);
  });

  test(`${transport} watch-only blocks new input while owned releases remain possible`, t => {
    const f = fixture(t, transport);
    const owner = f.control.captureTransport();
    f.control.setWatchOnly(true);
    f.control.sendInput("new input");
    assert.equal(f.sends(), 0);
    assert.equal(owner.sendInput("release"), true);
    assert.equal(f.sends(), 1);
  });
}

test("gateway uploads wait for queued bytes to drain before sending another chunk", async t => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const f = fixture(t, "gateway");
  f.endpoint.bufferedAmount = 2 * 1024 * 1024;
  const pending = f.control.sendControlFrameDrained(new ArrayBuffer(16));
  assert.equal(f.sends(), 0);
  f.endpoint.bufferedAmount = 0;
  t.mock.timers.tick(20);
  assert.equal(await pending, true);
  assert.equal(f.sends(), 1);
});

test("cancelled gateway uploads stop waiting without sending queued chunks", async t => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const f = fixture(t, "gateway");
  f.endpoint.bufferedAmount = 2 * 1024 * 1024;
  let active = true;
  const pending = f.control.captureTransport().sendDrained(new ArrayBuffer(16), () => active);
  active = false;
  t.mock.timers.tick(20);
  assert.equal(await pending, false);
  assert.equal(f.sends(), 0);
});
