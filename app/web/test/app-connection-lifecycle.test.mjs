import assert from "node:assert/strict";
import test from "node:test";
import { readFileSync } from "node:fs";
import vm from "node:vm";
import { LatestVideoSlot } from "../src/latest-slot.js";

const source = readFileSync(new URL("../src/app.js", import.meta.url), "utf8");
function deferred() { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; }
function fixture() {
  const probes = [], sockets = [], messages = [], statuses = [];
  class Socket {
    constructor(url) { this.url = url; this.events = new Map(); sockets.push(this); }
    addEventListener(name, callback) { this.events.set(name, callback); }
    close() { this.closed = true; }
    emit(name, data) { return this.events.get(name)?.(data); }
  }
  const context = vm.createContext({
    state: {}, connectionAttempt: 0, suppressAutoReconnect: false, userInitiatedDisconnect: false,
    probeDecoderSupport() { const pending = deferred(); probes.push(pending); return pending.promise; },
    reconnectScheduler: { clearTimers() {} }, resetSessionUi() {},
    teardownTransports() { context.state.socket?.close(); context.state.socket = null; },
    setStatus: text => statuses.push(text), rememberHost() {}, showSession() {}, startHealthLoop() {}, setupDragDrop() {},
    sessionFiles: {}, showOverlay() {}, setPathChip() {}, WebSocket: Socket,
    els: { wsUrl: { value: "" } }, localStorage: { setItem() {} },
    gatewayTokenFor: () => null, readSessionCredential() {}, GATEWAY_TOKEN_KEY: "token", GATEWAY_TOKEN_URL_KEY: "url",
    handleJsonMessage: event => messages.push(event), console,
  });
  const connect = source.match(/^async function connect\([^)]*\) \{[\s\S]*?^\}/m);
  assert.ok(connect);
  vm.runInContext(connect[0], context);
  return { context, probes, sockets, messages, statuses };
}

test("an older connection's delayed codec probe cannot replace the newer gateway", async () => {
  const f = fixture();
  const first = f.context.connect("wss://a.example", "A");
  const second = f.context.connect("wss://b.example", "B");
  f.probes[1].resolve(["H264"]);
  await second;
  f.probes[0].resolve(["H264"]);
  await first;
  assert.deepEqual(f.sockets.map(socket => socket.url), ["wss://b.example"]);
  assert.equal(f.context.state.socket, f.sockets[0]);
});

test("late open and data callbacks from an old socket cannot mutate its replacement", async () => {
  const f = fixture();
  const first = f.context.connect("wss://a.example", "A");
  f.probes[0].resolve(["H264"]); await first;
  const prior = f.sockets[0];
  const second = f.context.connect("wss://b.example", "B");
  f.probes[1].resolve(["H264"]); await second;
  prior.emit("open");
  assert.equal(f.context.els.wsUrl.value, "");
  await prior.emit("message", { data: JSON.stringify({ type: "clipboard", text: "retired" }) });
  assert.deepEqual(f.messages, []);
  await f.sockets[1].emit("message", { data: JSON.stringify({ type: "clipboard", text: "current" }) });
  assert.equal(f.messages.length, 1);
  assert.equal(f.messages[0].type, "clipboard");
  assert.equal(f.messages[0].text, "current");
});

test("clearing a queued video frame keeps its old drain from consuming the new session's frame", async () => {
  const slot = new LatestVideoSlot(), shown = [];
  slot.publish("old", frame => shown.push(`old:${frame}`));
  slot.clear();
  slot.publish("new", frame => shown.push(`new:${frame}`));
  await Promise.resolve();
  assert.deepEqual(shown, ["new:new"]);
});
